package com.example.mfs.balance;

import com.example.mfs.MfsProperties;
import com.example.mfs.common.ApiException;
import com.example.mfs.ledger.AccountType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * Read-only balance lookups by owner. Each lookup is a single SQL statement, so all the
 * accounts it reads come from one snapshot (a merchant's pending/available/reserve add up
 * even while a settlement is moving money between them). No row locks are taken.
 */
@Service
public class BalanceService {

    private final JdbcClient jdbc;
    private final String currency;

    public BalanceService(JdbcClient jdbc, MfsProperties props) {
        this.jdbc = jdbc;
        this.currency = props.currency();
    }

    public record CustomerBalance(long customerId, String msisdn, long walletAccountId, String currency,
                                  BigDecimal balance, String accountStatus) {
    }

    /**
     * pending: sum of the pending buckets (unsettled sales minus refunds; can be negative).
     * available: settled, awaiting payout. reserve: rolling hold. total = pending + available + reserve.
     */
    public record MerchantBalance(long merchantId, String merchantCode, String currency, BigDecimal pending,
                                  BigDecimal available, BigDecimal reserve, BigDecimal total) {
    }

    public CustomerBalance customer(long customerId) {
        return jdbc.sql("""
                        SELECT c.id, c.msisdn, a.id, a.currency, a.balance, a.status
                          FROM customers c
                          JOIN accounts a ON a.customer_id = c.id AND a.account_type = :t AND a.currency = :cur
                         WHERE c.id = :c""")
                .param("c", customerId).param("t", AccountType.WALLET).param("cur", currency)
                .query((rs, i) -> new CustomerBalance(rs.getLong(1), rs.getString(2), rs.getLong(3),
                        rs.getString(4), rs.getBigDecimal(5), rs.getString(6)))
                .optional()
                .orElseThrow(() -> ApiException.notFound("CUSTOMER_NOT_FOUND", "Unknown customer " + customerId));
    }

    public MerchantBalance merchant(long merchantId) {
        // Pending headers are never posted to (balance 0), so summing header + buckets is safe.
        return jdbc.sql("""
                        SELECT m.id, m.merchant_code,
                               COALESCE(SUM(a.balance) FILTER (WHERE a.account_type = :pending), 0),
                               COALESCE(SUM(a.balance) FILTER (WHERE a.account_type = :available), 0),
                               COALESCE(SUM(a.balance) FILTER (WHERE a.account_type = :reserve), 0)
                          FROM merchants m
                          LEFT JOIN accounts a ON a.merchant_id = m.id AND a.currency = :cur
                         WHERE m.id = :m
                         GROUP BY m.id, m.merchant_code""")
                .param("m", merchantId).param("cur", currency)
                .param("pending", AccountType.MERCHANT_PENDING)
                .param("available", AccountType.MERCHANT_AVAILABLE)
                .param("reserve", AccountType.MERCHANT_RESERVE)
                .query((rs, i) -> {
                    BigDecimal pending = rs.getBigDecimal(3);
                    BigDecimal available = rs.getBigDecimal(4);
                    BigDecimal reserve = rs.getBigDecimal(5);
                    return new MerchantBalance(rs.getLong(1), rs.getString(2), currency, pending, available,
                            reserve, pending.add(available).add(reserve));
                })
                .optional()
                .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "Unknown merchant " + merchantId));
    }
}
