package com.example.mfs.ledger;

import com.example.mfs.ledger.data.BalanceRow;
import com.example.mfs.ledger.data.Leg;
import com.example.mfs.ledger.data.PostedEntry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static java.math.BigDecimal.ZERO;
import static org.springframework.transaction.annotation.Propagation.MANDATORY;

/**
 * The only code path that changes account balances. Each call is one balanced
 * posting group (source_type, source_id); the DB re-checks the balance at commit.
 */
@Service
public class LedgerService {

    public static final String SRC_TRANSACTION = "TRANSACTION";
    public static final String SRC_SETTLEMENT = "SETTLEMENT";
    public static final String SRC_PAYOUT = "PAYOUT";

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Applies the legs (zero-amount legs are dropped) and writes ledger entries.
     * Balance updates happen in ascending account id order to keep the global lock order.
     *
     * @param transactionId transactions.id when sourceType is TRANSACTION, else null
     */
    @Transactional(propagation = MANDATORY)
    public List<PostedEntry> post(String sourceType, UUID sourceId, UUID transactionId, List<Leg> legs) {
        List<Leg> effective = legs.stream().filter(l -> l.amount().signum() != 0).toList();
        if (effective.isEmpty()) {
            throw new IllegalArgumentException("Posting has no legs");
        }
        BigDecimal debit = ZERO;
        BigDecimal credit = ZERO;
        for (Leg l : effective) {
            if (l.amount().signum() < 0 || l.amount().scale() > 2) {
                throw new IllegalArgumentException("Invalid leg amount " + l.amount());
            }
            if (l.direction() == 'D') {
                debit = debit.add(l.amount());
            } else if (l.direction() == 'C') {
                credit = credit.add(l.amount());
            } else {
                throw new IllegalArgumentException("Invalid direction " + l.direction());
            }
        }
        if (debit.compareTo(credit) != 0) {
            throw new IllegalArgumentException("Unbalanced posting: debit " + debit + " != credit " + credit);
        }

        List<Leg> ordered = new ArrayList<>(effective);
        ordered.sort(Comparator.comparingLong(Leg::accountId));   // stable sort keeps leg order per account

        List<PostedEntry> posted = new ArrayList<>(ordered.size());
        for (Leg leg : ordered) {
            // The accounts CHECK (allow_negative OR balance >= 0) is the last line of defence.
            BalanceRow row = jdbc.sql("""
                               UPDATE accounts
                                  SET balance = balance + :delta, version = version + 1, updated_at = now()
                                WHERE id = :id AND status <> 'CLOSED'
                            RETURNING balance, currency""")
                    .param("delta", leg.signedDelta()).param("id", leg.accountId())
                    .query((rs, i) -> new BalanceRow(rs.getBigDecimal("balance"), rs.getString("currency")))
                    .optional()
                    .orElseThrow(() -> new IllegalStateException("Account " + leg.accountId() + " missing or closed"));

            posted.add(jdbc.sql("""
                               INSERT INTO ledger_entries (transaction_id, source_type, source_id, account_id,
                                                           direction, amount, balance_after, currency)
                               VALUES (:tx, :st, :sid, :acc, :dir, :amt, :bal, :cur)
                            RETURNING id, ledger_seq""")
                    .param("tx", transactionId).param("st", sourceType).param("sid", sourceId)
                    .param("acc", leg.accountId()).param("dir", String.valueOf(leg.direction()))
                    .param("amt", leg.amount()).param("bal", row.balance()).param("cur", row.currency())
                    .query((rs, i) -> new PostedEntry(rs.getLong("id"), leg.accountId(), leg.direction(),
                            leg.amount(), row.balance(), rs.getLong("ledger_seq")))
                    .single());
        }
        return posted;
    }

}
