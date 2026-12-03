package com.example.mfs.onboarding;

import com.example.mfs.onboarding.data.Agent;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class AgentRepository {

    static final RowMapper<Agent> MAPPER = (rs, _) -> new Agent(
            rs.getLong("id"), rs.getString("agent_code"), rs.getString("msisdn"), rs.getString("name"),
            rs.getString("status"));

    private final JdbcClient jdbc;

    public AgentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Agent> findById(long id) {
        return jdbc.sql("SELECT * FROM agents WHERE id = :id").param("id", id).query(MAPPER).optional();
    }

    public Optional<Agent> findByCode(String code) {
        return jdbc.sql("SELECT * FROM agents WHERE agent_code = :c").param("c", code).query(MAPPER).optional();
    }
}
