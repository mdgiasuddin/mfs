package com.example.mfs.balance;

import com.example.mfs.balance.data.AgentBalance;
import com.example.mfs.balance.data.CustomerBalance;
import com.example.mfs.balance.data.MerchantBalance;
import com.example.mfs.common.ApiException;
import com.example.mfs.config.MfsProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

import static com.example.mfs.ledger.data.AccountType.AGENT_FEE_PENDING;
import static com.example.mfs.ledger.data.AccountType.AGENT_WALLET;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_AVAILABLE;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_PENDING;
import static com.example.mfs.ledger.data.AccountType.MERCHANT_RESERVE;
import static com.example.mfs.ledger.data.AccountType.WALLET;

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

    public CustomerBalance customer(long customerId) {
        return jdbc.sql("""
                        SELECT c.id, c.msisdn, a.id, a.currency, a.balance, a.status
                          FROM customers c
                          JOIN accounts a ON a.customer_id = c.id AND a.account_type = :t AND a.currency = :cur
                         WHERE c.id = :c""")
                .param("c", customerId).param("t", WALLET).param("cur", currency)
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
                .param("pending", MERCHANT_PENDING)
                .param("available", MERCHANT_AVAILABLE)
                .param("reserve", MERCHANT_RESERVE)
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

    /**
     * pendingCommission sums the commission fixed on the agent's cash-outs after its last agent
     * settlement (same range and partition bound the settler uses, index-only).
     */
    public AgentBalance agent(long agentId) {
        return jdbc.sql("""
                        WITH last AS (
                            SELECT to_seq, cutoff_at FROM agent_settlements
                             WHERE agent_id = :a ORDER BY to_seq DESC LIMIT 1)
                        SELECT ag.id, ag.agent_code, w.id, w.currency, w.balance, w.status, p.balance,
                               (SELECT COALESCE(SUM(t.agent_commission), 0) FROM transactions t
                                 WHERE t.agent_id = ag.id AND t.txn_type = 'CASH_OUT'
                                   AND t.status IN ('SUCCESS', 'REVERSED')
                                   AND t.ledger_seq > COALESCE((SELECT to_seq FROM last), 0)
                                   AND t.id >= uuidv7_floor(COALESCE((SELECT cutoff_at FROM last), ag.created_at)
                                                            - INTERVAL '1 day'))
                          FROM agents ag
                          JOIN accounts w ON w.agent_id = ag.id AND w.account_type = :wallet AND w.currency = :cur
                          JOIN accounts p ON p.agent_id = ag.id AND p.account_type = :pending AND p.currency = :cur
                         WHERE ag.id = :a""")
                .param("a", agentId).param("cur", currency)
                .param("wallet", AGENT_WALLET).param("pending", AGENT_FEE_PENDING)
                .query((rs, _) -> new AgentBalance(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                        rs.getBigDecimal(5), rs.getString(6), rs.getBigDecimal(7), rs.getBigDecimal(8)))
                .optional()
                .orElseThrow(() -> ApiException.notFound("AGENT_NOT_FOUND", "Unknown agent " + agentId));
    }
}
