package com.example.mfs.onboarding;

import com.example.mfs.common.ApiException;
import com.example.mfs.common.Money;
import com.example.mfs.config.MfsProperties;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.onboarding.data.AgentResponse;
import com.example.mfs.onboarding.data.CreateAgentRequest;
import com.example.mfs.onboarding.data.CreateCashOutFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateCustomerRequest;
import com.example.mfs.onboarding.data.CreateFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateMerchantRequest;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.FeeRuleResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Objects;

import static com.example.mfs.ledger.data.AccountType.AGENT_FEE_PENDING;
import static com.example.mfs.ledger.data.AccountType.AGENT_WALLET;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_AVAILABLE;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_PENDING;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_RESERVE;
import static com.example.mfs.ledger.data.AccountType.WALLET;

@Service
public class OnboardingService {

    private final JdbcClient jdbc;
    private final AccountRepository accounts;
    private final MerchantRepository merchants;
    private final String currency;

    public OnboardingService(JdbcClient jdbc, AccountRepository accounts, MerchantRepository merchants,
                             MfsProperties props) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.merchants = merchants;
        this.currency = props.currency();
    }

    @Transactional
    public CustomerResponse createCustomer(CreateCustomerRequest req) {
        long customerId;
        try {
            customerId = jdbc.sql("""
                            INSERT INTO customers (msisdn, full_name, kyc_level) VALUES (:m, :n, :k) RETURNING id""")
                    .param("m", req.msisdn()).param("n", req.fullName())
                    .param("k", Objects.requireNonNullElse(req.kycLevel(), 1))
                    .query(Long.class).single();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("CUSTOMER_EXISTS", "MSISDN already registered");
        }
        long wallet = accounts.insert("CUSTOMER", customerId, null, WALLET, null, null, currency, false);
        return new CustomerResponse(customerId, req.msisdn(), wallet);
    }

    @Transactional
    public MerchantResponse createMerchant(CreateMerchantRequest req) {
        int buckets = Objects.requireNonNullElse(req.pendingBuckets(), 4);
        long merchantId;
        try {
            merchantId = jdbc.sql("""
                            INSERT INTO merchants (merchant_code, legal_name, settlement_cycle, payout_bank_code,
                                                   payout_account_no, min_payout_amount, reserve_bps, pending_buckets)
                            VALUES (:code, :name, :cycle, :bank, :acc, :min, :res, :b) RETURNING id""")
                    .param("code", req.merchantCode()).param("name", req.legalName())
                    .param("cycle", Objects.requireNonNullElse(req.settlementCycle(), "T+1"))
                    .param("bank", req.payoutBankCode()).param("acc", req.payoutAccountNo())
                    .param("min", Objects.requireNonNullElse(req.minPayoutAmount(), BigDecimal.ZERO))
                    .param("res", Objects.requireNonNullElse(req.reserveBps(), 0))
                    .param("b", buckets)
                    .query(Long.class).single();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("MERCHANT_EXISTS", "Merchant code already registered");
        }
        // Header row groups the buckets and is never posted to.
        long header = accounts.insert("MERCHANT", null, merchantId, MERCHANT_PENDING, null, null, currency, false);
        for (int b = 0; b < buckets; b++) {
            // Buckets may go negative: a refund after settlement debits pending, and the
            // merchant-level net (sum of buckets) is what settlement nets and HOLDs on.
            accounts.insert("MERCHANT", null, merchantId, MERCHANT_PENDING, header, b, currency, true);
        }
        long available = accounts.insert("MERCHANT", null, merchantId, MERCHANT_AVAILABLE, null, null, currency, false);
        long reserve = accounts.insert("MERCHANT", null, merchantId, MERCHANT_RESERVE, null, null, currency, false);
        return new MerchantResponse(merchantId, req.merchantCode(), header, buckets, available, reserve);
    }

    /**
     * An agent gets an AGENT_WALLET (its e-money float, funded by float-in) and an
     * AGENT_FEE_PENDING account (cash-out charges until the daily agent settlement).
     */
    @Transactional
    public AgentResponse createAgent(CreateAgentRequest req) {
        long agentId;
        try {
            agentId = jdbc.sql("""
                            INSERT INTO agents (agent_code, msisdn, name) VALUES (:code, :m, :n) RETURNING id""")
                    .param("code", req.agentCode()).param("m", req.msisdn()).param("n", req.name())
                    .query(Long.class).single();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("AGENT_EXISTS", "Agent code or MSISDN already registered");
        }
        long wallet = accounts.insertAgentAccount(agentId, AGENT_WALLET, currency);
        long feePending = accounts.insertAgentAccount(agentId, AGENT_FEE_PENDING, currency);
        return new AgentResponse(agentId, req.agentCode(), wallet, feePending);
    }

    @Transactional
    public FeeRuleResponse addCashOutFeeRule(CreateCashOutFeeRuleRequest req) {
        try {
            long id = jdbc.sql("""
                            INSERT INTO cash_out_fee_rules (effective_from, effective_to, fee_bps, fixed_fee, agent_share_bps)
                            VALUES (:from, :to, :fee, :fixed, :share) RETURNING id""")
                    .param("from", req.effectiveFrom()).param("to", req.effectiveTo())
                    .param("fee", req.feeBps())
                    .param("fixed", Objects.requireNonNullElse(req.fixedFee(), Money.zero()))
                    .param("share", req.agentShareBps())
                    .query(Long.class).single();
            return new FeeRuleResponse(id);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("FEE_RULE_OVERLAP", "Fee rule overlaps an existing rule or is invalid");
        }
    }

    @Transactional
    public FeeRuleResponse addFeeRule(long merchantId, CreateFeeRuleRequest req) {
        merchants.findById(merchantId)
                .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "Unknown merchant " + merchantId));
        BigDecimal fixed = Objects.requireNonNullElse(req.fixedFee(), Money.zero());
        try {
            long id = jdbc.sql("""
                            INSERT INTO merchant_fee_rules (merchant_id, effective_from, effective_to, mdr_bps, fixed_fee, tax_bps)
                            VALUES (:m, :from, :to, :mdr, :fixed, :tax) RETURNING id""")
                    .param("m", merchantId).param("from", req.effectiveFrom()).param("to", req.effectiveTo())
                    .param("mdr", req.mdrBps()).param("fixed", fixed)
                    .param("tax", Objects.requireNonNullElse(req.taxBps(), 0))
                    .query(Long.class).single();
            return new FeeRuleResponse(id);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("FEE_RULE_OVERLAP", "Fee rule overlaps an existing rule or is invalid");
        }
    }
}
