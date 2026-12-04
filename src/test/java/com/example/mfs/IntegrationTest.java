package com.example.mfs;

import com.example.mfs.config.MfsProperties;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.onboarding.OnboardingService;
import com.example.mfs.onboarding.data.AgentResponse;
import com.example.mfs.onboarding.data.CreateAgentRequest;
import com.example.mfs.onboarding.data.CreateCashOutFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateCustomerRequest;
import com.example.mfs.onboarding.data.CreateFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateMerchantRequest;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import com.example.mfs.payment.PaymentService;
import com.example.mfs.payment.data.CashInRequest;
import com.example.mfs.payment.data.FloatInRequest;
import com.example.mfs.payout.StubBankGateway;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.mfs.ledger.data.AccountType.FLOAT;
import static com.example.mfs.payout.data.Status.CONFIRMED;
import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs against the local Postgres (database mfs_test), rebuilt from migrations before each test.
 */
@SpringBootTest
@ActiveProfiles("test")
public abstract class IntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    protected Flyway flyway;
    @Autowired
    protected JdbcClient jdbc;
    @Autowired
    protected OnboardingService onboardingService;
    @Autowired
    protected PaymentService paymentService;
    @Autowired
    protected AccountRepository accountRepository;
    @Autowired
    protected StubBankGateway bankGateway;
    @Autowired
    protected MfsProperties props;

    /**
     * Agent that funds test customers (float-in + cash-in), created on first use in each test.
     */
    private AgentResponse agentResponse;

    @BeforeEach
    void resetDatabase() {
        agentResponse = null;
        flyway.clean();
        flyway.migrate();
        bankGateway.reset();
        bankGateway.setMode(CONFIRMED);
    }

    protected static String key() {
        return UUID.randomUUID().toString();
    }

    protected static BigDecimal amt(String v) {
        return new BigDecimal(v);
    }

    protected CustomerResponse customer(String balance) {
        int n = SEQ.incrementAndGet();
        CustomerResponse c = onboardingService.createCustomer(
                new CreateCustomerRequest("01700" + String.format("%06d", n), "Customer " + n, 1));
        if (new BigDecimal(balance).signum() > 0) {
            if (agentResponse == null) {
                agentResponse = agent();
            }
            floatIn(agentResponse, balance);
            paymentService.cashIn(key(), agentResponse.agentId(), new CashInRequest(c.msisdn(), amt(balance)));
        }
        return c;
    }

    protected AgentResponse agent() {
        int n = SEQ.incrementAndGet();
        return onboardingService.createAgent(new CreateAgentRequest("A" + n, "01800" + String.format("%06d", n), "Agent " + n));
    }

    protected void floatIn(AgentResponse agent, String amount) {
        paymentService.floatIn(key(), new FloatInRequest(agent.agentId(), amt(amount)));
    }

    protected void cashOutRule(int feeBps, String fixedFee, int agentShareBps) {
        onboardingService.addCashOutFeeRule(new CreateCashOutFeeRuleRequest(LocalDate.of(2020, 1, 1), null, feeBps,
                amt(fixedFee), agentShareBps));
    }

    protected MerchantResponse merchant(String cycle, int mdrBps, String fixedFee, int taxBps, int reserveBps,
                                        String minPayout) {
        int n = SEQ.incrementAndGet();
        MerchantResponse m = onboardingService.createMerchant(new CreateMerchantRequest("M" + n, "Merchant " + n, cycle,
                "BANK01", "ACC" + n, amt(minPayout), reserveBps, 4));
        onboardingService.addFeeRule(m.merchantId(), new CreateFeeRuleRequest(LocalDate.of(2020, 1, 1), null, mdrBps,
                amt(fixedFee), taxBps));
        return m;
    }

    protected BigDecimal balance(long accountId) {
        return accountRepository.findById(accountId).orElseThrow().balance();
    }

    protected BigDecimal walletBalance(long customerId) {
        return accountRepository.findWallet(customerId, "BDT").orElseThrow().balance();
    }

    protected BigDecimal pendingTotal(long merchantId) {
        return accountRepository.pendingBuckets(merchantId, "BDT").stream().map(a -> a.balance())
                .reduce(ZERO, BigDecimal::add);
    }

    /**
     * Header plus buckets (FEE_REVENUE, TAX_PAYABLE and BANK_PAYOUT_CLEARING are bucketed).
     */
    protected BigDecimal systemBalance(String type) {
        return jdbc.sql("SELECT COALESCE(SUM(balance), 0) FROM accounts WHERE owner_type = 'SYSTEM' AND account_type = :t")
                .param("t", type).query(BigDecimal.class).single();
    }

    /**
     * Settleable transactions of the merchant after its last settled range (none are marked any more).
     */
    protected long unsettledRows(long merchantId) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM transactions
                         WHERE merchant_id = :m AND txn_type IN ('P2M', 'REFUND') AND status IN ('SUCCESS', 'REVERSED')
                           AND ledger_seq > COALESCE((SELECT MAX(to_seq) FROM merchant_settlements
                                                       WHERE merchant_id = :m AND status <> 'HELD'), 0)""")
                .param("m", merchantId).query(Long.class).single();
    }

    protected String merchantCode(MerchantResponse m) {
        return m.merchantCode();
    }

    protected LocalDate today() {
        return LocalDate.now(props.zone());
    }

    /**
     * Double-entry from zero: all balances sum to zero and every balance equals its ledger replay.
     */
    protected void assertLedgerConsistent() {
        assertThat(jdbc.sql("SELECT COALESCE(SUM(balance), 0) FROM accounts").query(BigDecimal.class).single())
                .isEqualByComparingTo("0");
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM accounts a
                         WHERE a.balance <> (SELECT COALESCE(SUM(CASE direction WHEN 'C' THEN amount ELSE -amount END), 0)
                                               FROM ledger_entries l WHERE l.account_id = a.id)""")
                .query(Long.class).single()).isZero();
        assertThat(systemBalance(FLOAT)).isLessThanOrEqualTo(ZERO);
    }
}
