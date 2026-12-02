package com.example.mfs.payment;

import com.example.mfs.common.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * Idempotency rows are written in the same DB transaction as the money movement.
 * A concurrent duplicate blocks on the primary key until the first request commits
 * (then replays its stored response) or rolls back (then proceeds as the first).
 */
@Service
public class IdempotencyService {

    public record Key(String clientType, long clientId, String idempotencyKey) {
    }

    public record Stored(String status, int responseCode, String responseBody) {
        public boolean completed() {
            return "COMPLETED".equals(status);
        }
    }

    private final JdbcClient jdbc;

    public IdempotencyService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Empty when this request owns the key; otherwise the stored result to replay.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Stored> begin(Key key, String requestHash) {
        if (key.idempotencyKey() == null || key.idempotencyKey().isBlank() || key.idempotencyKey().length() > 64) {
            throw ApiException.unprocessable("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1..64 characters");
        }
        int inserted = jdbc.sql("""
                        INSERT INTO idempotency_keys (client_type, client_id, idempotency_key, request_hash)
                        VALUES (:t, :c, :k, :h) ON CONFLICT DO NOTHING""")
                .param("t", key.clientType()).param("c", key.clientId()).param("k", key.idempotencyKey())
                .param("h", requestHash)
                .update();
        if (inserted == 1) {
            return Optional.empty();
        }
        record Row(String hash, String status, Integer code, String body) {
        }
        Row row = jdbc.sql("""
                        SELECT request_hash, status, response_code, response_body::text AS body
                          FROM idempotency_keys WHERE client_type = :t AND client_id = :c AND idempotency_key = :k""")
                .param("t", key.clientType()).param("c", key.clientId()).param("k", key.idempotencyKey())
                .query((rs, i) -> new Row(rs.getString(1), rs.getString(2),
                        rs.getObject(3) == null ? null : rs.getInt(3), rs.getString(4)))
                .single();
        if (!row.hash().equals(requestHash)) {
            throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request");
        }
        if ("IN_PROGRESS".equals(row.status())) {
            // Unreachable in practice (the row commits with its final status), kept as a guard.
            throw ApiException.conflict("REQUEST_IN_PROGRESS", "A request with this Idempotency-Key is in progress");
        }
        return Optional.of(new Stored(row.status(), row.code(), row.body()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void finish(Key key, boolean success, UUID transactionId, int responseCode, String responseJson) {
        jdbc.sql("""
                        UPDATE idempotency_keys
                           SET status = :s, transaction_id = :tx, response_code = :rc, response_body = CAST(:rb AS jsonb)
                         WHERE client_type = :t AND client_id = :c AND idempotency_key = :k""")
                .param("s", success ? "COMPLETED" : "FAILED").param("tx", transactionId)
                .param("rc", responseCode).param("rb", responseJson)
                .param("t", key.clientType()).param("c", key.clientId()).param("k", key.idempotencyKey())
                .update();
    }
}
