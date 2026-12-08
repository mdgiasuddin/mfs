package com.example.mfs.payout;

import com.example.mfs.common.Sql;
import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.config.MfsProperties;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.LedgerService;
import com.example.mfs.ledger.data.Account;
import com.example.mfs.ledger.data.Leg;
import com.example.mfs.onboarding.data.Merchant;
import com.example.mfs.outbox.OutboxRepository;
import com.example.mfs.payout.data.BankResult;
import com.example.mfs.payout.data.Claimed;
import com.example.mfs.payout.data.ProcessSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.example.mfs.ledger.LedgerService.SRC_PAYOUT;
import static com.example.mfs.ledger.data.AccountType.BANK_PAYOUT_CLEARING;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_AVAILABLE;
import static org.springframework.transaction.annotation.Propagation.MANDATORY;

/**
 * Payout lifecycle. Money leaves MERCHANT_AVAILABLE when the payout is CREATED (so a
 * second sweep can't pay it twice) and returns only if the payout is CANCELLED.
 * <pre>
 *   CREATED --claim--> SENT --bank ok--> CONFIRMED   (settlements -> PAID)
 *                        |--pending---> SENT (polled via status())
 *                        '--rejected--> FAILED --retry--> SENT ... --max attempts--> CANCELLED (funds returned)
 * </pre>
 * The bank call happens outside any DB transaction; a crash between claim and result
 * leaves the payout SENT, and it is resolved by asking the bank for its status.
 */
@Slf4j
@Service
public class PayoutService {

    private final JdbcClient jdbc;
    private final TransactionTemplate transactionTemplate;
    private final AccountRepository accountRepository;
    private final LedgerService ledgerService;
    private final OutboxRepository outboxRepository;
    private final BankGateway bankGateway;
    private final UuidV7Generator uuidV7Generator;
    private final MfsProperties props;

    public PayoutService(
            JdbcClient jdbc,
            TransactionTemplate transactionTemplate,
            AccountRepository accountRepository,
            LedgerService ledgerService,
            OutboxRepository outboxRepository,
            BankGateway bankGateway,
            UuidV7Generator uuidV7Generator,
            MfsProperties props
    ) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.accountRepository = accountRepository;
        this.ledgerService = ledgerService;
        this.outboxRepository = outboxRepository;
        this.bankGateway = bankGateway;
        this.uuidV7Generator = uuidV7Generator;
        this.props = props;
    }

    /**
     * Called inside the settlement transaction. Pays out the whole available balance
     * (today's net plus anything carried over below min_payout_amount or returned by a
     * canceled payout) if the merchant is ACTIVE, has bank details and meets the minimum.
     * The clearing leg goes to the merchant's BANK_PAYOUT_CLEARING bucket, so parallel
     * settlements don't queue on one row.
     */
    @Transactional(propagation = MANDATORY)
    public Optional<UUID> sweepIfEligible(Merchant merchant, UUID settlementId, long availableAccountId) {
        if (merchant.isNotActive() || !merchant.hasPayoutDetails()) {
            return Optional.empty();
        }
        Account available = accountRepository.lockInOrder(List.of(availableAccountId)).getFirst();
        BigDecimal amount = available.balance();
        if (amount.signum() <= 0 || amount.compareTo(merchant.minPayoutAmount()) < 0) {
            return Optional.empty();
        }
        UUID payoutId = uuidV7Generator.nextId();
        jdbc.sql("""
                        INSERT INTO payouts (id, merchant_settlement_id, merchant_id, amount, bank_code, bank_account_no)
                        VALUES (:id, :ms, :m, :amt, :bank, :acc)""")
                .param("id", payoutId).param("ms", settlementId).param("m", merchant.id()).param("amt", amount)
                .param("bank", merchant.payoutBankCode()).param("acc", merchant.payoutAccountNo())
                .update();
        long clearing = accountRepository.systemBucket(BANK_PAYOUT_CLEARING, available.currency(), merchant.id());
        ledgerService.post(SRC_PAYOUT, payoutId, null,
                List.of(Leg.debit(availableAccountId, amount), Leg.credit(clearing, amount)));
        jdbc.sql("""
                        UPDATE merchant_settlements SET status = 'PAYOUT_PENDING', payout_id = :p
                         WHERE merchant_id = :m AND status = 'POSTED'""")
                .param("p", payoutId).param("m", merchant.id()).update();
        outboxRepository.append("PAYOUT", payoutId, "PAYOUT_CREATED",
                Map.of("payoutId", payoutId, "merchantId", merchant.id(), "amount", amount));
        return Optional.of(payoutId);
    }

    /**
     * One worker pass: claim due payouts, call the bank, record results.
     */
    public ProcessSummary processDue() {
        List<Claimed> claimed = transactionTemplate.execute(_ -> claim());
        int confirmed = 0, pending = 0, failed = 0, cancelled = 0;
        for (Claimed c : claimed) {
            BankResult result;
            try {
                result = c.resubmit()
                        ? bankGateway.submit(c.id(), c.bankCode(), c.accountNo(), c.amount())
                        : bankGateway.status(c.id());
            } catch (RuntimeException e) {
                // Outcome unknown: stay SENT, next pass asks the bank for status.
                log.warn("Bank call failed for payout {}", c.id(), e);
                continue;
            }
            String applied = transactionTemplate.execute(s -> apply(c, result));
            switch (applied) {
                case "CONFIRMED" -> confirmed++;
                case "SENT" -> pending++;
                case "FAILED" -> failed++;
                case "CANCELLED" -> cancelled++;
                default -> {
                }
            }
        }
        return new ProcessSummary(claimed.size(), confirmed, pending, failed, cancelled);
    }

    private List<Claimed> claim() {
        // CREATED/FAILED-and-due are (re)submitted; SENT past its deadline is polled for status.
        List<Claimed> due = jdbc.sql("""
                        SELECT id, merchant_id, amount, bank_code, bank_account_no, status, attempt_count
                          FROM payouts
                         WHERE status IN ('CREATED','FAILED','SENT') AND next_attempt_at <= now()
                         ORDER BY id
                         LIMIT :n
                           FOR UPDATE SKIP LOCKED""")
                .param("n", props.payout().batchSize())
                .query((rs, i) -> new Claimed(Sql.uuid(rs, "id"), rs.getLong(2), rs.getBigDecimal(3), rs.getString(4),
                        rs.getString(5), !"SENT".equals(rs.getString(6)), rs.getInt(7)))
                .list();
        for (Claimed claimed : due) {
            jdbc.sql("""
                            UPDATE payouts
                               SET status = 'SENT',
                                   attempt_count = attempt_count + CASE WHEN :resubmit THEN 1 ELSE 0 END,
                                   sent_at = CASE WHEN :resubmit THEN now() ELSE sent_at END,
                                   next_attempt_at = now() + CAST(:timeout AS interval)
                             WHERE id = :id""")
                    .param("resubmit", claimed.resubmit()).param("timeout", props.payout().sentTimeout().toSeconds() + " seconds")
                    .param("id", claimed.id()).update();
        }
        return due.stream()
                .map(c -> new Claimed(c.id(), c.merchantId(), c.amount(), c.bankCode(), c.accountNo(), c.resubmit(),
                        c.attempts() + (c.resubmit() ? 1 : 0)))
                .toList();
    }

    private String apply(Claimed claimed, BankResult result) {
        String current = jdbc.sql("SELECT status FROM payouts WHERE id = :id FOR UPDATE")
                .param("id", claimed.id()).query(String.class).single();
        if (!"SENT".equals(current)) {
            return current;   // someone else already resolved it
        }
        switch (result.status()) {
            case CONFIRMED -> {
                jdbc.sql("""
                                UPDATE payouts SET status = 'CONFIRMED', bank_reference = :ref, confirmed_at = now(),
                                                   last_error = NULL WHERE id = :id""")
                        .param("ref", result.bankReference()).param("id", claimed.id()).update();
                jdbc.sql("UPDATE merchant_settlements SET status = 'PAID' WHERE payout_id = :id")
                        .param("id", claimed.id()).update();
                outboxRepository.append("PAYOUT", claimed.id(), "PAYOUT_CONFIRMED",
                        Map.of("payoutId", claimed.id(), "merchantId", claimed.merchantId(), "amount", claimed.amount(),
                                "bankReference", String.valueOf(result.bankReference())));
                return "CONFIRMED";
            }
            case PENDING -> {
                jdbc.sql("""
                                UPDATE payouts SET bank_reference = :ref,
                                       next_attempt_at = now() + CAST(:poll AS interval) WHERE id = :id""")
                        .param("ref", result.bankReference()).param("poll", props.payout().pollDelay().toSeconds() + " seconds")
                        .param("id", claimed.id()).update();
                return "SENT";
            }
            default -> {
                if (claimed.attempts() >= props.payout().maxAttempts()) {
                    cancel(claimed, result.error());
                    return "CANCELLED";
                }
                jdbc.sql("""
                                UPDATE payouts SET status = 'FAILED', last_error = :err,
                                       next_attempt_at = now() + CAST(:backoff AS interval) WHERE id = :id""")
                        .param("err", result.error()).param("backoff", props.payout().retryBackoff().toSeconds() + " seconds")
                        .param("id", claimed.id()).update();
                return "FAILED";
            }
        }
    }

    /**
     * Gives the money back to MERCHANT_AVAILABLE; the next settlement sweep pays it again.
     */
    private void cancel(Claimed claimed, String error) {
        jdbc.sql("UPDATE payouts SET status = 'CANCELLED', last_error = :err WHERE id = :id")
                .param("err", error).param("id", claimed.id()).update();
        String cur = props.currency();
        long available = accountRepository.merchantAccount(claimed.merchantId(), MERCHANT_AVAILABLE, cur).id();
        long clearing = accountRepository.systemBucket(BANK_PAYOUT_CLEARING, cur, claimed.merchantId());
        ledgerService.post(SRC_PAYOUT, claimed.id(), null,
                List.of(Leg.debit(clearing, claimed.amount()), Leg.credit(available, claimed.amount())));
        jdbc.sql("UPDATE merchant_settlements SET status = 'POSTED', payout_id = NULL WHERE payout_id = :id")
                .param("id", claimed.id()).update();
        outboxRepository.append("PAYOUT", claimed.id(), "PAYOUT_CANCELLED",
                Map.of("payoutId", claimed.id(), "merchantId", claimed.merchantId(), "amount", claimed.amount(),
                        "error", String.valueOf(error)));
        log.error("Payout {} cancelled after {} attempts: {}", claimed.id(), claimed.attempts(), error);
    }
}
