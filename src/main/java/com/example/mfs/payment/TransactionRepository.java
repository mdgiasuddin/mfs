package com.example.mfs.payment;

import com.example.mfs.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * transactions is range-partitioned by UTC day on its UUIDv7 id. Every query here carries an
 * id predicate, so it touches only the partitions it needs.
 */
@Repository
public class TransactionRepository {

    public record NewTxn(UUID id, String txnRef, String txnType, String status, long payerAccountId,
                         long payeeAccountId, Long merchantId, BigDecimal amount, String currency,
                         UUID relatedTxnId, String failureCode) {
    }

    public record TxnRow(UUID id, String txnRef, String txnType, String status, long payerAccountId,
                         long payeeAccountId, Long merchantId, BigDecimal amount, String currency,
                         OffsetDateTime createdAt) {
    }

    private final JdbcClient jdbc;

    public TransactionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts and returns created_at (derived from the id). ledger_seq is assigned by the
     * database after it has locked the merchant's pending bucket (trg_txn_assign_seq).
     */
    public OffsetDateTime insert(NewTxn t) {
        return jdbc.sql("""
                           INSERT INTO transactions (id, txn_ref, txn_type, status, payer_account_id, payee_account_id,
                                                     merchant_id, amount, currency, related_txn_id, failure_code)
                           VALUES (:id, :ref, :type, :status, :payer, :payee, :m, :amt, :cur, :rel, :fail)
                        RETURNING created_at""")
                .param("id", t.id()).param("ref", t.txnRef()).param("type", t.txnType()).param("status", t.status())
                .param("payer", t.payerAccountId()).param("payee", t.payeeAccountId()).param("m", t.merchantId())
                .param("amt", t.amount()).param("cur", t.currency()).param("rel", t.relatedTxnId())
                .param("fail", t.failureCode())
                .query((rs, i) -> Sql.odt(rs, "created_at")).single();
    }

    /**
     * Locks the original row; serialises concurrent refunds against the same sale.
     * The id is the partition key, so this reads one partition.
     */
    public Optional<TxnRow> lockById(UUID id) {
        return jdbc.sql("""
                        SELECT id, txn_ref, txn_type, status, payer_account_id, payee_account_id, merchant_id,
                               amount, currency, created_at
                          FROM transactions WHERE id = :id FOR UPDATE""")
                .param("id", id)
                .query((rs, i) -> new TxnRow(Sql.uuid(rs, "id"), rs.getString("txn_ref"), rs.getString("txn_type"),
                        rs.getString("status"), rs.getLong("payer_account_id"), rs.getLong("payee_account_id"),
                        Sql.nullableLong(rs, "merchant_id"), rs.getBigDecimal("amount"), rs.getString("currency"),
                        Sql.odt(rs, "created_at")))
                .optional();
    }

    /**
     * Refunds are created after their original, so their ids are larger (enforced by a CHECK):
     * {@code id > :id} skips every partition older than the sale.
     */
    public BigDecimal refundedTotal(UUID originalTxnId) {
        return jdbc.sql("""
                        SELECT COALESCE(SUM(amount), 0) FROM transactions
                         WHERE related_txn_id = :id AND id > :id
                           AND txn_type = 'REFUND' AND status = 'SUCCESS'""")
                .param("id", originalTxnId).query(BigDecimal.class).single();
    }
}
