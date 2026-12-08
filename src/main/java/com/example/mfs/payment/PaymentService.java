package com.example.mfs.payment;

import com.example.mfs.common.ApiException;
import com.example.mfs.common.Hashing;
import com.example.mfs.common.Money;
import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.config.MfsProperties;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.LedgerService;
import com.example.mfs.ledger.data.Account;
import com.example.mfs.ledger.data.Leg;
import com.example.mfs.onboarding.AgentRepository;
import com.example.mfs.onboarding.MerchantRepository;
import com.example.mfs.onboarding.data.Agent;
import com.example.mfs.onboarding.data.Merchant;
import com.example.mfs.outbox.OutboxRepository;
import com.example.mfs.payment.data.CashInRequest;
import com.example.mfs.payment.data.CashOutFeeRule;
import com.example.mfs.payment.data.CashOutRequest;
import com.example.mfs.payment.data.ErrorBody;
import com.example.mfs.payment.data.FloatInRequest;
import com.example.mfs.payment.data.Key;
import com.example.mfs.payment.data.NewTxn;
import com.example.mfs.payment.data.Outcome;
import com.example.mfs.payment.data.P2mRequest;
import com.example.mfs.payment.data.P2pRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.payment.data.Plan;
import com.example.mfs.payment.data.RefundRequest;
import com.example.mfs.payment.data.Stored;
import com.example.mfs.payment.data.TxnRow;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static com.example.mfs.ledger.data.AccountType.AGENT_FEE_PENDING;
import static com.example.mfs.ledger.data.AccountType.AGENT_WALLET;
import static com.example.mfs.ledger.data.AccountType.FLOAT;

/**
 * P2P, P2M, refund, agent float-in, cash-in and cash-out. Each request is one DB transaction:
 * idempotency key -> UUIDv7 id -> resolve/validate -> lock accounts in id order -> transaction row
 * -> balanced ledger posting -> outbox event -> idempotency result.
 * <p>
 * Business declines (insufficient funds, inactive account) are committed as a FAILED
 * transaction + FAILED idempotency row so retries return the same answer. Validation
 * errors roll back entirely (nothing is recorded; a corrected retry may reuse the key).
 */
@Service
public class PaymentService {

    private static final DateTimeFormatter REF_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

    private final TransactionTemplate transactionTemplate;
    private final JdbcClient jdbc;
    private final IdempotencyService idempotencyService;
    private final TransactionRepository transactionRepository;
    private final UuidV7Generator uuidV7Generator;
    private final AccountRepository accountRepository;
    private final MerchantRepository merchantRepository;
    private final AgentRepository agentRepository;
    private final LedgerService ledgerService;
    private final OutboxRepository outboxRepository;
    private final JsonMapper jsonMapper;
    private final MfsProperties props;

    public PaymentService(
            TransactionTemplate transactionTemplate,
            JdbcClient jdbc,
            IdempotencyService idempotencyService,
            TransactionRepository transactionRepository,
            UuidV7Generator uuidV7Generator,
            AccountRepository accountRepository,
            MerchantRepository merchantRepository,
            AgentRepository agentRepository,
            LedgerService ledgerService,
            OutboxRepository outboxRepository,
            JsonMapper jsonMapper,
            MfsProperties props
    ) {
        this.transactionTemplate = transactionTemplate;
        this.jdbc = jdbc;
        this.idempotencyService = idempotencyService;
        this.transactionRepository = transactionRepository;
        this.uuidV7Generator = uuidV7Generator;
        this.accountRepository = accountRepository;
        this.merchantRepository = merchantRepository;
        this.agentRepository = agentRepository;
        this.ledgerService = ledgerService;
        this.outboxRepository = outboxRepository;
        this.jsonMapper = jsonMapper;
        this.props = props;
    }

    public PaymentResponse p2p(String idemKey, P2pRequest req) {
        BigDecimal amount = Money.requirePositive(req.amount());
        String hash = Hashing.sha256Hex("P2P|" + req.payerCustomerId() + "|" + req.payeeMsisdn() + "|" + amount);
        return execute(new Key("CUSTOMER", req.payerCustomerId(), idemKey), hash, amount, _ -> {
            Account payer = activeCustomerWallet(req.payerCustomerId());
            long payeeCustomer = jdbc.sql("SELECT id FROM customers WHERE msisdn = :m")
                    .param("m", req.payeeMsisdn()).query(Long.class).optional()
                    .orElseThrow(() -> ApiException.notFound("PAYEE_NOT_FOUND", "No customer with that MSISDN"));
            Account payee = activeCustomerWallet(payeeCustomer);
            if (payer.id() == payee.id()) {
                throw ApiException.unprocessable("SAME_ACCOUNT", "Payer and payee must differ");
            }
            return Plan.merchant("P2P", payer.id(), payee.id(), null, null, "P2P_COMPLETED");
        });
    }

    public PaymentResponse p2m(String idemKey, P2mRequest req) {
        BigDecimal amount = Money.requirePositive(req.amount());
        String hash = Hashing.sha256Hex("P2M|" + req.payerCustomerId() + "|" + req.merchantCode() + "|" + amount);
        return execute(new Key("CUSTOMER", req.payerCustomerId(), idemKey), hash, amount, txnId -> {
            Account payer = activeCustomerWallet(req.payerCustomerId());
            Merchant merchant = merchantRepository.findByCode(req.merchantCode())
                    .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "Unknown merchant"));
            if (merchant.isNotActive()) {
                throw ApiException.unprocessable("MERCHANT_NOT_ACTIVE", "Merchant cannot accept payments");
            }
            Account bucket = AccountRepository.pickBucket(accountRepository.pendingBuckets(merchant.id(), props.currency()), txnId);
            return Plan.merchant("P2M", payer.id(), bucket.id(), merchant.id(), null, "P2M_COMPLETED");
        });
    }

    public PaymentResponse refund(String idemKey, long merchantId, RefundRequest req) {
        BigDecimal amount = Money.requirePositive(req.amount());
        String hash = Hashing.sha256Hex("REFUND|" + merchantId + "|" + req.originalTransactionId() + "|" + amount);
        return execute(new Key("MERCHANT", merchantId, idemKey), hash, amount, txnId -> {
            TxnRow original = transactionRepository.lockById(req.originalTransactionId())
                    .orElseThrow(() -> ApiException.notFound("TRANSACTION_NOT_FOUND", "Original transaction not found"));
            if (!"P2M".equals(original.txnType()) || !"SUCCESS".equals(original.status())
                    || original.merchantId() == null || original.merchantId() != merchantId) {
                throw ApiException.unprocessable("NOT_REFUNDABLE", "Only successful P2M sales of this merchant can be refunded");
            }
            BigDecimal remaining = original.amount().subtract(transactionRepository.refundedTotal(original.id()));
            if (amount.compareTo(remaining) > 0) {
                throw ApiException.unprocessable("REFUND_EXCEEDS_ORIGINAL",
                        "Refund exceeds the refundable amount " + remaining);
            }
            // Debit a pending bucket even if the sale is already settled: the next run nets
            // it against new sales, and HOLDs the merchant if the net would go negative.
            Account bucket = AccountRepository.pickBucket(accountRepository.pendingBuckets(merchantId, props.currency()), txnId);
            return Plan.merchant("REFUND", bucket.id(), original.payerAccountId(), merchantId, original.id(),
                    "REFUND_COMPLETED");
        });
    }

    /**
     * Admin: issues e-money from the FLOAT system account into an agent's wallet. This is the
     * only way e-money enters the system; customers are funded by agents (cash-in).
     */
    public PaymentResponse floatIn(String idemKey, FloatInRequest req) {
        BigDecimal amount = Money.requirePositive(req.amount());
        String hash = Hashing.sha256Hex("FLOAT_IN|" + req.agentId() + "|" + amount);
        return execute(new Key("SYSTEM", 0, idemKey), hash, amount, _ -> {
            Agent agent = activeAgent(agentRepository.findById(req.agentId()));
            Account wallet = accountRepository.agentAccount(agent.id(), AGENT_WALLET, props.currency());
            Account floatAcc = accountRepository.systemAccount(FLOAT, props.currency());
            return Plan.agent("FLOAT_IN", floatAcc.id(), wallet.id(), agent.id(), "FLOAT_IN_COMPLETED");
        });
    }

    /**
     * Agent cash-in: the customer hands over cash, the agent's wallet pays the customer's wallet.
     * Free of charge.
     */
    public PaymentResponse cashIn(String idemKey, long agentId, CashInRequest req) {
        BigDecimal amount = Money.requirePositive(req.amount());
        String hash = Hashing.sha256Hex("CASH_IN|" + agentId + "|" + req.customerMsisdn() + "|" + amount);
        return execute(new Key("AGENT", agentId, idemKey), hash, amount, _ -> {
            Agent agent = activeAgent(agentRepository.findById(agentId));
            Account agentWallet = accountRepository.agentAccount(agent.id(), AGENT_WALLET, props.currency());
            long customerId = jdbc.sql("SELECT id FROM customers WHERE msisdn = :m")
                    .param("m", req.customerMsisdn()).query(Long.class).optional()
                    .orElseThrow(() -> ApiException.notFound("CUSTOMER_NOT_FOUND", "No customer with that MSISDN"));
            Account wallet = activeCustomerWallet(customerId);
            return Plan.agent("CASH_IN", agentWallet.id(), wallet.id(), agent.id(), "CASH_IN_COMPLETED");
        });
    }

    /**
     * Customer cash-out at an agent. The customer is debited amount + charge; the agent's wallet
     * gets amount at once (it pays the cash), the charge waits in the agent's AGENT_FEE_PENDING
     * until the daily agent settlement splits it into the agent's commission and system revenue.
     * Charge and commission are fixed now, from the rule in force on the transaction's business day.
     */
    public PaymentResponse cashOut(String idemKey, CashOutRequest req) {
        BigDecimal amount = Money.requirePositive(req.amount());
        String hash = Hashing.sha256Hex("CASH_OUT|" + req.payerCustomerId() + "|" + req.agentCode() + "|" + amount);
        return execute(new Key("CUSTOMER", req.payerCustomerId(), idemKey), hash, amount, txnId -> {
            Account payer = activeCustomerWallet(req.payerCustomerId());
            Agent agent = activeAgent(agentRepository.findByCode(req.agentCode()));
            String cur = props.currency();
            Account agentWallet = accountRepository.agentAccount(agent.id(), AGENT_WALLET, cur);
            Account feePending = accountRepository.agentAccount(agent.id(), AGENT_FEE_PENDING, cur);
            CashOutFeeRule rule = cashOutFeeRule(LocalDate.ofInstant(UuidV7Generator.timestamp(txnId), props.zone()));
            BigDecimal fee = Money.bps(amount, rule.feeBps()).add(rule.fixedFee());
            BigDecimal commission = Money.bps(fee, rule.agentShareBps());
            return new Plan("CASH_OUT", payer.id(), agentWallet.id(), null, agent.id(), null, fee, commission,
                    feePending.id(), "CASH_OUT_COMPLETED");
        });
    }

    private PaymentResponse execute(Key key, String hash, BigDecimal amount, Function<UUID, Plan> planner) {
        Outcome outcome = transactionTemplate.execute(_ -> {
            var stored = idempotencyService.begin(key, hash);
            if (stored.isPresent()) {
                return replay(stored.get());
            }
            UUID txnId = uuidV7Generator.nextId();
            Plan plan = planner.apply(txnId);

            List<Long> ids = new ArrayList<>(List.of(plan.payerAccountId(), plan.payeeAccountId()));
            if (plan.charged()) {
                ids.add(plan.feeAccountId());
            }
            List<Account> locked = accountRepository.lockInOrder(ids);
            Account payer = find(locked, plan.payerAccountId());
            Account payee = find(locked, plan.payeeAccountId());
            Account feeAcc = plan.charged() ? find(locked, plan.feeAccountId()) : null;
            if (!payer.currency().equals(payee.currency())
                    || (feeAcc != null && !payer.currency().equals(feeAcc.currency()))) {
                throw ApiException.unprocessable("CURRENCY_MISMATCH", "Accounts use different currencies");
            }

            BigDecimal fee = plan.fee();
            BigDecimal total = amount.add(fee);
            String failure = null;
            if (payer.isNotActive() || payee.isNotActive() || (feeAcc != null && feeAcc.isNotActive())) {
                failure = "ACCOUNT_NOT_ACTIVE";
            } else if (!payer.canDebit(total)) {
                failure = "INSUFFICIENT_FUNDS";
            }
            String txnRef = txnRef(plan.txnType(), txnId);
            boolean ok = failure == null;
            var created = transactionRepository.insert(new NewTxn(txnId, txnRef, plan.txnType(), ok ? "SUCCESS" : "FAILED",
                    payer.id(), payee.id(), plan.merchantId(), plan.agentId(), amount, fee, plan.agentCommission(),
                    payer.currency(), plan.relatedTxnId(), failure));

            if (!ok) {
                String message = "INSUFFICIENT_FUNDS".equals(failure) ? "Insufficient balance" : "Account is not active";
                ErrorBody body = new ErrorBody(failure, message, txnId);
                idempotencyService.finish(key, false, txnId, 422, jsonMapper.writeValueAsString(body));
                return new Outcome(null, toException(422, body));
            }

            List<Leg> legs = new ArrayList<>(List.of(Leg.debit(payer.id(), total), Leg.credit(payee.id(), amount)));
            if (feeAcc != null) {
                legs.add(Leg.credit(feeAcc.id(), fee));   // a zero fee leg is dropped by post()
            }
            ledgerService.post(LedgerService.SRC_TRANSACTION, txnId, txnId, legs);

            PaymentResponse response = new PaymentResponse(txnId, txnRef, plan.txnType(), "SUCCESS", amount, fee,
                    total, payer.currency(), payer.id(), payee.id(), plan.merchantId(), plan.agentId(),
                    plan.relatedTxnId(), created);
            outboxRepository.append("TRANSACTION", txnId, plan.eventType(), Map.ofEntries(
                    Map.entry("transactionId", txnId), Map.entry("txnRef", txnRef),
                    Map.entry("txnType", plan.txnType()), Map.entry("amount", amount), Map.entry("fee", fee),
                    Map.entry("agentCommission", plan.agentCommission()), Map.entry("currency", payer.currency()),
                    Map.entry("payerAccountId", payer.id()), Map.entry("payeeAccountId", payee.id()),
                    Map.entry("merchantId", plan.merchantId() == null ? "" : plan.merchantId()),
                    Map.entry("agentId", plan.agentId() == null ? "" : plan.agentId())));
            idempotencyService.finish(key, true, txnId, 201, jsonMapper.writeValueAsString(response));
            return new Outcome(response, null);
        });
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.response();
    }

    private Outcome replay(Stored stored) {
        if (stored.completed()) {
            return new Outcome(jsonMapper.readValue(stored.responseBody(), PaymentResponse.class), null);
        }
        return new Outcome(null, toException(stored.responseCode(), jsonMapper.readValue(stored.responseBody(), ErrorBody.class)));
    }

    private static ApiException toException(int status, ErrorBody body) {
        return new ApiException(HttpStatus.valueOf(status), body.code(), body.message());
    }

    /**
     * Customer-facing reference: type + business date of the id (mfs.zone) + 12 Crockford
     * base32 characters from the id's random bits, e.g. {@code P2M20261202K7Q3M9X1A2BC}.
     * Not guaranteed unique (60 random bits per day); the id is the unique key.
     */
    private String txnRef(String txnType, UUID txnId) {
        LocalDate day = LocalDate.ofInstant(UuidV7Generator.timestamp(txnId), props.zone());
        long bits = txnId.getLeastSignificantBits();
        char[] code = new char[12];
        for (int i = 11; i >= 0; i--) {
            code[i] = CROCKFORD[(int) (bits & 31)];
            bits >>>= 5;
        }
        return txnType + day.format(REF_DATE) + new String(code);
    }

    private Account activeCustomerWallet(long customerId) {
        String status = jdbc.sql("SELECT status FROM customers WHERE id = :id").param("id", customerId)
                .query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("CUSTOMER_NOT_FOUND", "Unknown customer " + customerId));
        if (!"ACTIVE".equals(status)) {
            throw ApiException.unprocessable("CUSTOMER_NOT_ACTIVE", "Customer " + customerId + " is " + status);
        }
        return accountRepository.findWallet(customerId, props.currency())
                .orElseThrow(() -> new IllegalStateException("Customer " + customerId + " has no wallet"));
    }

    private static Agent activeAgent(Optional<Agent> found) {
        Agent agent = found.orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Unknown agent"));
        if (agent.isNotActive()) {
            throw ApiException.unprocessable("AGENT_NOT_ACTIVE", "Agent " + agent.agentCode() + " is " + agent.status());
        }
        return agent;
    }

    private CashOutFeeRule cashOutFeeRule(LocalDate day) {
        return jdbc.sql("""
                        SELECT id, fee_bps, fixed_fee, agent_share_bps FROM cash_out_fee_rules
                         WHERE effective_from <= :d AND (effective_to IS NULL OR effective_to > :d)""")
                .param("d", day)
                .query((rs, i) -> new CashOutFeeRule(rs.getLong(1), rs.getInt(2), rs.getBigDecimal(3), rs.getInt(4)))
                .optional()
                .orElseThrow(() -> ApiException.unprocessable("NO_CASH_OUT_FEE_RULE",
                        "No cash-out fee rule in force on " + day));
    }

    private static Account find(List<Account> locked, long id) {
        return locked.stream().filter(a -> a.id() == id).findFirst()
                .orElseThrow(() -> new IllegalStateException("Account " + id + " not found"));
    }
}
