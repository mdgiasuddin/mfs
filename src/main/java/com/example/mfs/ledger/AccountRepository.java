package com.example.mfs.ledger;

import com.example.mfs.common.Sql;
import com.example.mfs.ledger.data.Account;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AccountRepository {

    static final String COLUMNS = """
            id, owner_type, customer_id, merchant_id, agent_id, account_type, parent_account_id, bucket_no,
            currency, balance, allow_negative, status\s""";

    static final RowMapper<Account> MAPPER = (rs, i) -> new Account(
            rs.getLong("id"), rs.getString("owner_type"), Sql.nullableLong(rs, "customer_id"),
            Sql.nullableLong(rs, "merchant_id"), Sql.nullableLong(rs, "agent_id"), rs.getString("account_type"),
            Sql.nullableLong(rs, "parent_account_id"),
            rs.getObject("bucket_no") == null ? null : rs.getInt("bucket_no"),
            rs.getString("currency"), rs.getBigDecimal("balance"), rs.getBoolean("allow_negative"),
            rs.getString("status"));

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Row-locks the given accounts in ascending id order (the global lock order that
     * prevents deadlocks between concurrent transfers).
     */
    public List<Account> lockInOrder(Collection<Long> ids) {
        List<Long> sorted = new ArrayList<>(ids.stream().distinct().sorted().toList());
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = ANY(CAST(:ids AS bigint[])) ORDER BY id FOR UPDATE")
                .param("ids", Sql.bigintArray(sorted))
                .query(MAPPER).list();
    }

    public Optional<Account> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = :id")
                .param("id", id).query(MAPPER).optional();
    }

    public Optional<Account> findWallet(long customerId, String currency) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE customer_id = :c AND currency = :cur AND account_type = 'WALLET'")
                .param("c", customerId).param("cur", currency).query(MAPPER).optional();
    }

    /**
     * Header (non-bucket) merchant account of the given type.
     */
    public Account merchantAccount(long merchantId, String accountType, String currency) {
        return jdbc.sql("SELECT " + COLUMNS + """
                        FROM accounts WHERE merchant_id = :m AND account_type = :t
                         AND currency = :cur AND bucket_no IS NULL""")
                .param("m", merchantId).param("t", accountType).param("cur", currency)
                .query(MAPPER).optional()
                .orElseThrow(() -> new IllegalStateException(
                        "Merchant " + merchantId + " has no " + accountType + " account"));
    }

    /**
     * The agent's account of the given type (AGENT_WALLET or AGENT_FEE_PENDING).
     */
    public Account agentAccount(long agentId, String accountType, String currency) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE agent_id = :a AND account_type = :t AND currency = :cur")
                .param("a", agentId).param("t", accountType).param("cur", currency)
                .query(MAPPER).optional()
                .orElseThrow(() -> new IllegalStateException("Agent " + agentId + " has no " + accountType + " account"));
    }

    /**
     * MERCHANT_PENDING bucket accounts, ordered by bucket_no.
     */
    public List<Account> pendingBuckets(long merchantId, String currency) {
        return jdbc.sql("SELECT " + COLUMNS + """
                        FROM accounts WHERE merchant_id = :m AND account_type = 'MERCHANT_PENDING'
                         AND currency = :cur AND bucket_no IS NOT NULL ORDER BY bucket_no""")
                .param("m", merchantId).param("cur", currency).query(MAPPER).list();
    }

    /**
     * The single system account of a type (FLOAT), or the header of a bucketed one
     * (FEE_REVENUE, TAX_PAYABLE, BANK_PAYOUT_CLEARING), which is never posted to; use
     * {@link #systemBucket} for those.
     */
    public Account systemAccount(String accountType, String currency) {
        return jdbc.sql("SELECT " + COLUMNS + """
                        FROM accounts WHERE owner_type = 'SYSTEM' AND account_type = :t AND currency = :cur
                         AND bucket_no IS NULL""")
                .param("t", accountType).param("cur", currency).query(MAPPER).optional()
                .orElseThrow(() -> new IllegalStateException("Missing system account " + accountType));
    }

    /**
     * Bucket of a bucketed system account for {@code ownerId}, a merchant or agent id (id mod
     * bucket count). Concurrent settlements of different owners mostly hit different rows; one
     * merchant always uses the same bucket, so a payout and its cancellation touch the same row.
     */
    public long systemBucket(String accountType, String currency, long ownerId) {
        List<Long> buckets = jdbc.sql("""
                        SELECT id FROM accounts
                         WHERE owner_type = 'SYSTEM' AND account_type = :t AND currency = :cur
                           AND bucket_no IS NOT NULL ORDER BY bucket_no""")
                .param("t", accountType).param("cur", currency).query(Long.class).list();
        if (buckets.isEmpty()) {
            throw new IllegalStateException("System account " + accountType + " has no buckets");
        }
        return buckets.get((int) Math.floorMod(ownerId, (long) buckets.size()));
    }

    public long insert(String ownerType, Long customerId, Long merchantId, String accountType,
                       Long parentId, Integer bucketNo, String currency, boolean allowNegative) {
        return jdbc.sql("""
                        INSERT INTO accounts (owner_type, customer_id, merchant_id, account_type,
                                              parent_account_id, bucket_no, currency, allow_negative)
                        VALUES (:ot, :c, :m, :t, :p, :b, :cur, :neg) RETURNING id""")
                .param("ot", ownerType).param("c", customerId).param("m", merchantId).param("t", accountType)
                .param("p", parentId).param("b", bucketNo).param("cur", currency).param("neg", allowNegative)
                .query(Long.class).single();
    }

    public long insertAgentAccount(long agentId, String accountType, String currency) {
        return jdbc.sql("""
                        INSERT INTO accounts (owner_type, agent_id, account_type, currency, allow_negative)
                        VALUES ('AGENT', :a, :t, :cur, FALSE) RETURNING id""")
                .param("a", agentId).param("t", accountType).param("cur", currency)
                .query(Long.class).single();
    }

    /**
     * Picks the pending bucket for a transaction from the random bits of its UUIDv7.
     */
    public static Account pickBucket(List<Account> buckets, UUID txnId) {
        if (buckets.isEmpty()) {
            throw new IllegalStateException("Merchant has no pending buckets");
        }
        return buckets.get((int) Long.remainderUnsigned(txnId.getLeastSignificantBits(), buckets.size()));
    }
}
