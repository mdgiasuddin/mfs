package com.example.mfs.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.UUID;

import static org.springframework.transaction.annotation.Propagation.MANDATORY;

/**
 * Transactional outbox: events commit atomically with the state change; Debezium/poller publishes them.
 */
@Repository
public class OutboxRepository {

    private final JdbcClient jdbc;
    private final JsonMapper jsonMapper;

    public OutboxRepository(JdbcClient jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    @Transactional(propagation = MANDATORY)
    public void append(String aggregateType, UUID aggregateId, String eventType, Map<String, ?> payload) {
        jdbc.sql("""
                        INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, payload)
                        VALUES (:at, :aid, :et, CAST(:p AS jsonb))""")
                .param("at", aggregateType).param("aid", aggregateId).param("et", eventType)
                .param("p", jsonMapper.writeValueAsString(payload))
                .update();
    }
}
