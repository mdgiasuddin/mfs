package com.example.mfs.payout;

import com.example.mfs.MfsProperties;
import com.example.mfs.common.Sql;
import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.ledger.Account;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.AccountType;
import com.example.mfs.ledger.LedgerService;
import com.example.mfs.ledger.Leg;
import com.example.mfs.onboarding.Merchant;
import com.example.mfs.outbox.OutboxRepository;
import com.example.mfs.payout.BankGateway.BankResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Payout lifecycle. Money leaves MERCHANT_AVAILABLE when the payout is CREATED (so a
 * second sweep can't pay it twice) and returns only if the payout is CANCELLED.
 * <pre>
 *   CREATED --claim--> SENT --bank ok--> CONFIRMED   (settlements -> PAID)
 *                        |--pending---> SENT (polled via status())
 *                        '--rejected--> FAILED --retry--> SENT ... --max attempts--> CANCELLED (funds returned)
 * </pre>
 * The bank call happens outside any DB transaction; a crash between claim and result
 * leaves the payout SENT and it is resolved by asking the bank for its status.
 */
@Service
public class PayoutService {

    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

    public record ProcessSummary(int claimed, int confirmed, int pending, int failed, int cancelled) {
    }

    private record Claimed(UUID id, long merchantId, BigDecimal amount, String bankCode, String accountNo,
                           boolean resubmit, int attempts) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AccountRepository accounts;
    private final LedgerService ledger;
    private final OutboxRepository outbox;
    private final BankGateway bank;
    private final UuidV7Generator ids;
    private final MfsProperties props;

    public PayoutService(JdbcClient jdbc, TransactionTemplate tx, AccountRepository accounts, LedgerService ledger,
                         OutboxRepository outbox, BankGateway bank, UuidV7Generator ids, MfsProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.accounts = accounts;
        this.ledger = ledger;
        this.outbox = outbox;
        this.bank = bank;
        this.ids = ids;
        this.props = props;
    }

    /**
     * Called inside the settlement transaction. Pays out the whole available balance
     * (today's net plus anything carried over below min_payout_amount or returned by a
     * cancelled payout) if the merchant is ACTIVE, has bank details and meets the minimum.
     * The clearing leg goes to the merchant's BANK_PAYOUT_CLEARING bucket, so parallel
     * settlements don't queue on one row.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> sweepIfEligible(Merchant merchant, UUID settlementId, long availableAccountId) {
        if (merchant.isNotActive() || !merchant.hasPayoutDetails()) {
            return Optional.empty();
        }
        Account available = accounts.lockInOrder(List.of(availableAccountId)).getFirst();
        BigDecimal amount = available.balance();
        if (amount.signum() <= 0 || amount.compareTo(merchant.minPayoutAmount()) < 0) {
            return Optional.empty();
        }
        UUID payoutId = ids.nextId();
        jdbc.sql("""
                        INSERT INTO payouts (id, merchant_settlement_id, merchant_id, amount, bank_code, bank_account_no)
                        VALUES (:id, :ms, :m, :amt, :bank, :acc)""")
                .param("id", payoutId).param("ms", settlementId).param("m", merchant.id()).param("amt", amount)
                .param("bank", merchant.payoutBankCode()).param("acc", merchant.payoutAccountNo())
                .update();
        long clearing = accounts.systemBucket(AccountType.BANK_PAYOUT_CLEARING, available.currency(), merchant.id());
        ledger.post(LedgerService.SRC_PAYOUT, payoutId, null,
                List.of(Leg.debit(availableAccountId, amount), Leg.credit(clearing, amount)));
        jdbc.sql("""
                        UPDATE merchant_settlements SET status = 'PAYOUT_PENDING', payout_id = :p
                         WHERE merchant_id = :m AND status = 'POSTED'""")
                .param("p", payoutId).param("m", merchant.id()).update();
        outbox.append("PAYOUT", payoutId, "PAYOUT_CREATED",
                Map.of("payoutId", payoutId, "merchantId", merchant.id(), "amount", amount));
        return Optional.of(payoutId);
    }

    /**
     * One worker pass: claim due payouts, call the bank, record results.
     */
    public ProcessSummary processDue() {
        List<Claimed> claimed = tx.execute(s -> claim());
        int confirmed = 0, pending = 0, failed = 0, cancelled = 0;
        for (Claimed c : claimed) {
            BankResult result;
            try {
                result = c.resubmit()
                        ? bank.submit(c.id(), c.bankCode(), c.accountNo(), c.amount())
                        : bank.status(c.id());
            } catch (RuntimeException e) {
                // Outcome unknown: stay SENT, next pass asks the bank for status.
                log.warn("Bank call failed for payout {}", c.id(), e);
                continue;
            }
            String applied = tx.execute(s -> apply(c, result));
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
        for (Claimed c : due) {
            jdbc.sql("""
                            UPDATE payouts
                               SET status = 'SENT',
                                   attempt_count = attempt_count + CASE WHEN :resubmit THEN 1 ELSE 0 END,
                                   sent_at = CASE WHEN :resubmit THEN now() ELSE sent_at END,
                                   next_attempt_at = now() + CAST(:timeout AS interval)
                             WHERE id = :id""")
                    .param("resubmit", c.resubmit()).param("timeout", props.payout().sentTimeout().toSeconds() + " seconds")
                    .param("id", c.id()).update();
        }
        return due.stream()
                .map(c -> new Claimed(c.id(), c.merchantId(), c.amount(), c.bankCode(), c.accountNo(), c.resubmit(),
                        c.attempts() + (c.resubmit() ? 1 : 0)))
                .toList();
    }

    private String apply(Claimed c, BankResult r) {
        String current = jdbc.sql("SELECT status FROM payouts WHERE id = :id FOR UPDATE")
                .param("id", c.id()).query(String.class).single();
        if (!"SENT".equals(current)) {
            return current;   // someone else already resolved it
        }
        switch (r.status()) {
            case CONFIRMED -> {
                jdbc.sql("""
                                UPDATE payouts SET status = 'CONFIRMED', bank_reference = :ref, confirmed_at = now(),
                                                   last_error = NULL WHERE id = :id""")
                        .param("ref", r.bankReference()).param("id", c.id()).update();
                jdbc.sql("UPDATE merchant_settlements SET status = 'PAID' WHERE payout_id = :id")
                        .param("id", c.id()).update();
                outbox.append("PAYOUT", c.id(), "PAYOUT_CONFIRMED",
                        Map.of("payoutId", c.id(), "merchantId", c.merchantId(), "amount", c.amount(),
                                "bankReference", String.valueOf(r.bankReference())));
                return "CONFIRMED";
            }
            case PENDING -> {
                jdbc.sql("""
                                UPDATE payouts SET bank_reference = :ref,
                                       next_attempt_at = now() + CAST(:poll AS interval) WHERE id = :id""")
                        .param("ref", r.bankReference()).param("poll", props.payout().pollDelay().toSeconds() + " seconds")
                        .param("id", c.id()).update();
                return "SENT";
            }
            default -> {
                if (c.attempts() >= props.payout().maxAttempts()) {
                    cancel(c, r.error());
                    return "CANCELLED";
                }
                jdbc.sql("""
                                UPDATE payouts SET status = 'FAILED', last_error = :err,
                                       next_attempt_at = now() + CAST(:backoff AS interval) WHERE id = :id""")
                        .param("err", r.error()).param("backoff", props.payout().retryBackoff().toSeconds() + " seconds")
                        .param("id", c.id()).update();
                return "FAILED";
            }
        }
    }

    /**
     * Gives the money back to MERCHANT_AVAILABLE; the next settlement sweep pays it again.
     */
    private void cancel(Claimed c, String error) {
        jdbc.sql("UPDATE payouts SET status = 'CANCELLED', last_error = :err WHERE id = :id")
                .param("err", error).param("id", c.id()).update();
        String cur = props.currency();
        long available = accounts.merchantAccount(c.merchantId(), AccountType.MERCHANT_AVAILABLE, cur).id();
        long clearing = accounts.systemBucket(AccountType.BANK_PAYOUT_CLEARING, cur, c.merchantId());
        ledger.post(LedgerService.SRC_PAYOUT, c.id(), null,
                List.of(Leg.debit(clearing, c.amount()), Leg.credit(available, c.amount())));
        jdbc.sql("UPDATE merchant_settlements SET status = 'POSTED', payout_id = NULL WHERE payout_id = :id")
                .param("id", c.id()).update();
        outbox.append("PAYOUT", c.id(), "PAYOUT_CANCELLED",
                Map.of("payoutId", c.id(), "merchantId", c.merchantId(), "amount", c.amount(),
                        "error", String.valueOf(error)));
        log.error("Payout {} cancelled after {} attempts: {}", c.id(), c.attempts(), error);
    }
}
