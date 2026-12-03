package com.example.mfs.onboarding;

import com.example.mfs.onboarding.data.Merchant;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class MerchantRepository {

    static final RowMapper<Merchant> MAPPER = (rs, _) -> new Merchant(
            rs.getLong("id"), rs.getString("merchant_code"), rs.getString("legal_name"), rs.getString("status"),
            rs.getString("settlement_cycle"), rs.getString("payout_bank_code"), rs.getString("payout_account_no"),
            rs.getBigDecimal("min_payout_amount"), rs.getInt("reserve_bps"), rs.getInt("pending_buckets"));

    private final JdbcClient jdbc;

    public MerchantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Merchant> findById(long id) {
        return jdbc.sql("SELECT * FROM merchants WHERE id = :id").param("id", id).query(MAPPER).optional();
    }

    public Optional<Merchant> findByCode(String code) {
        return jdbc.sql("SELECT * FROM merchants WHERE merchant_code = :c").param("c", code).query(MAPPER).optional();
    }
}
