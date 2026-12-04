package com.example.mfs.settlement;

import com.example.mfs.common.ApiException;
import com.example.mfs.settlement.data.CheckResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ;

/**
 * Post-run checks, written to reconciliation_reports. All reads of a pass run in one
 * REPEATABLE READ snapshot so concurrent payments can't produce false mismatches.
 * <p>
 * Every read of a partitioned table is bounded to the run: a settlement's transactions by its
 * ledger_seq range and id lower bound (scan_from), ledger_entries by created_at >= the run's
 * start. The balance check reads only the entries since each account's last checkpoint.
 */
@Service
public class ReconciliationService {

    private final JdbcClient jdbc;
    private final TransactionTemplate snapshotTxTemplate;
    private final TransactionTemplate writeTxTemplate;
    private final JsonMapper jsonMapper;

    public ReconciliationService(JdbcClient jdbc, PlatformTransactionManager transactionManager, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.snapshotTxTemplate = new TransactionTemplate(transactionManager);
        // One snapshot for all checks. Not read-only: check 9 advances ledger_checkpoints.
        this.snapshotTxTemplate.setIsolationLevel(ISOLATION_REPEATABLE_READ);
        this.writeTxTemplate = new TransactionTemplate(transactionManager);
    }

    public List<CheckResult> reconcileRun(long runId) {
        List<CheckResult> results = snapshotTxTemplate.execute(s -> runChecks(runId));
        writeTxTemplate.executeWithoutResult(s -> results.forEach(r -> save(runId, r)));
        return results;
    }

    private List<CheckResult> runChecks(long runId) {
        List<CheckResult> out = new ArrayList<>();
        String merchantPosted = "SELECT id FROM merchant_settlements WHERE run_id = :run AND status <> 'HELD'";
        String agentPosted = "SELECT id FROM agent_settlements WHERE run_id = :run";
        String allPosted = merchantPosted + " UNION ALL " + agentPosted;
        // Cash-outs covered by the run's agent settlements.
        String settledCashOuts = """
                 FROM agent_settlements s
                 JOIN transactions t ON t.agent_id = s.agent_id
                                    AND t.ledger_seq > s.from_seq AND t.ledger_seq <= s.to_seq
                                    AND t.txn_type = 'CASH_OUT' AND t.status IN ('SUCCESS', 'REVERSED')
                                    AND t.id >= uuidv7_floor(s.scan_from)
                WHERE s.run_id = :run""";
        // Transactions covered by the run's posted settlements: each settlement's ledger_seq range.
        String settledTxns = """
                 FROM merchant_settlements ms
                 JOIN transactions t ON t.merchant_id = ms.merchant_id
                                    AND t.ledger_seq > ms.from_seq AND t.ledger_seq <= ms.to_seq
                                    AND t.txn_type IN ('P2M', 'REFUND') AND t.status IN ('SUCCESS', 'REVERSED')
                                    AND t.id >= uuidv7_floor(ms.scan_from)
                WHERE ms.run_id = :run AND ms.status <> 'HELD'""";
        // The run's ledger postings are newer than its start.
        String entriesOfRun = " AND l.created_at >= (SELECT started_at FROM settlement_runs WHERE id = :run)";

        // 1. What settled txns say left pending == what the ledger took out of pending.
        BigDecimal settledNet = amount("""
                SELECT COALESCE(SUM(CASE t.txn_type WHEN 'P2M' THEN t.amount ELSE -t.amount END), 0)
                """ + settledTxns, runId);
        BigDecimal pendingDecrease = amount("""
                SELECT COALESCE(SUM(CASE l.direction WHEN 'D' THEN l.amount ELSE -l.amount END), 0)
                  FROM ledger_entries l JOIN accounts a ON a.id = l.account_id
                 WHERE l.source_type = 'SETTLEMENT' AND a.account_type = 'MERCHANT_PENDING'
                   AND l.source_id IN (""" + merchantPosted + ")" + entriesOfRun, runId);
        out.add(check("PENDING_DECREASE_EQ_SETTLED", settledNet, pendingDecrease, Map.of()));

        // 2. gross - refunds = net + fee + tax + reserve (also a table CHECK; cheap belt and braces).
        out.add(check("GROSS_EQ_NET_PLUS_DEDUCTIONS",
                amount("SELECT COALESCE(SUM(gross_amount - refund_amount), 0) FROM merchant_settlements WHERE run_id = :run AND status <> 'HELD'", runId),
                amount("SELECT COALESCE(SUM(net_amount + fee_amount + tax_amount + reserve_amount), 0) FROM merchant_settlements WHERE run_id = :run AND status <> 'HELD'", runId),
                Map.of()));

        // 3. Settlement net == what was credited to MERCHANT_AVAILABLE by settlement postings.
        out.add(check("NET_EQ_AVAILABLE_CREDIT",
                amount("SELECT COALESCE(SUM(net_amount), 0) FROM merchant_settlements WHERE run_id = :run AND status <> 'HELD'", runId),
                amount("""
                        SELECT COALESCE(SUM(CASE l.direction WHEN 'C' THEN l.amount ELSE -l.amount END), 0)
                          FROM ledger_entries l JOIN accounts a ON a.id = l.account_id
                         WHERE l.source_type = 'SETTLEMENT' AND a.account_type = 'MERCHANT_AVAILABLE'
                           AND l.source_id IN (""" + merchantPosted + ")" + entriesOfRun, runId),
                Map.of()));

        // 4. Settlement postings (merchant and agent) balance.
        out.add(check("SETTLEMENT_LEDGER_BALANCED",
                amount("SELECT COALESCE(SUM(amount), 0) FROM ledger_entries l WHERE source_type = 'SETTLEMENT' AND direction = 'D' AND source_id IN (" + allPosted + ")" + entriesOfRun, runId),
                amount("SELECT COALESCE(SUM(amount), 0) FROM ledger_entries l WHERE source_type = 'SETTLEMENT' AND direction = 'C' AND source_id IN (" + allPosted + ")" + entriesOfRun, runId),
                Map.of()));

        // 5. Transactions in the settled ranges == txn_count recorded.
        out.add(check("TXN_COUNT_MATCH",
                amount("SELECT COALESCE(SUM(txn_count), 0) FROM merchant_settlements WHERE run_id = :run AND status <> 'HELD'", runId),
                amount("SELECT COUNT(*) " + settledTxns, runId),
                Map.of()));

        // 6. Agents: the charges of the settled cash-outs == what left AGENT_FEE_PENDING.
        out.add(check("AGENT_PENDING_DECREASE_EQ_SETTLED",
                amount("SELECT COALESCE(SUM(t.fee_amount), 0)" + settledCashOuts, runId),
                amount("""
                        SELECT COALESCE(SUM(CASE l.direction WHEN 'D' THEN l.amount ELSE -l.amount END), 0)
                          FROM ledger_entries l JOIN accounts a ON a.id = l.account_id
                         WHERE l.source_type = 'SETTLEMENT' AND a.account_type = 'AGENT_FEE_PENDING'
                           AND l.source_id IN (""" + agentPosted + ")" + entriesOfRun, runId),
                Map.of()));

        // 7. Agents: the commissions fixed on the settled cash-outs == what the agent wallets got.
        out.add(check("AGENT_COMMISSION_EQ_WALLET_CREDIT",
                amount("SELECT COALESCE(SUM(t.agent_commission), 0)" + settledCashOuts, runId),
                amount("""
                        SELECT COALESCE(SUM(CASE l.direction WHEN 'C' THEN l.amount ELSE -l.amount END), 0)
                          FROM ledger_entries l JOIN accounts a ON a.id = l.account_id
                         WHERE l.source_type = 'SETTLEMENT' AND a.account_type = 'AGENT_WALLET'
                           AND l.source_id IN (""" + agentPosted + ")" + entriesOfRun, runId),
                Map.of()));

        // 8. Cash-outs in the settled agent ranges == txn_count recorded.
        out.add(check("AGENT_TXN_COUNT_MATCH",
                amount("SELECT COALESCE(SUM(txn_count), 0) FROM agent_settlements WHERE run_id = :run", runId),
                amount("SELECT COUNT(*)" + settledCashOuts, runId),
                Map.of()));

        // 9. Stored balance == ledger for every account of the run's merchants and agents, incrementally:
        //      expected = checkpoint.balance + SUM(entries with ledger_seq > checkpoint.ledger_seq)
        //    An account's entries are written under its row lock, so in this snapshot the visible
        //    entries are a prefix of its ledger_seq order and the new checkpoint is exact. Entries
        //    after a checkpoint can't predate it by more than a transaction's lifetime, hence the
        //    one-day created_at margin that lets the read prune old partitions. Accounts without a
        //    checkpoint are replayed in full once. Matching accounts get a new checkpoint; a
        //    mismatching one keeps its old checkpoint so it stays reported until fixed.
        List<Map<String, Object>> drift = jdbc.sql("""
                        WITH acc AS (
                            SELECT a.id, a.account_type, a.balance,
                                   c.ledger_seq AS cp_seq, c.balance AS cp_balance, c.checked_at AS cp_at
                              FROM accounts a LEFT JOIN ledger_checkpoints c ON c.account_id = a.id
                             WHERE a.merchant_id IN (SELECT merchant_id FROM merchant_settlements WHERE run_id = :run)
                                OR a.agent_id IN (SELECT agent_id FROM agent_settlements WHERE run_id = :run)),
                        calc AS (
                            SELECT acc.id, acc.account_type, acc.balance,
                                   COALESCE(acc.cp_balance, 0) + COALESCE(d.delta, 0) AS ledger,
                                   COALESCE(d.max_seq, acc.cp_seq, 0) AS seq
                              FROM acc
                              LEFT JOIN LATERAL (
                                   SELECT SUM(CASE l.direction WHEN 'C' THEN l.amount ELSE -l.amount END) AS delta,
                                          MAX(l.ledger_seq) AS max_seq
                                     FROM ledger_entries l
                                    WHERE l.account_id = acc.id
                                      AND l.ledger_seq > COALESCE(acc.cp_seq, 0)
                                      AND l.created_at >= COALESCE(acc.cp_at - INTERVAL '1 day', '-infinity')) d ON TRUE),
                        saved AS (
                            INSERT INTO ledger_checkpoints AS cp (account_id, ledger_seq, balance, checked_at)
                            SELECT id, seq, balance, now() FROM calc WHERE balance = ledger
                            ON CONFLICT (account_id) DO UPDATE
                               SET ledger_seq = EXCLUDED.ledger_seq, balance = EXCLUDED.balance,
                                   checked_at = EXCLUDED.checked_at
                             WHERE cp.ledger_seq <= EXCLUDED.ledger_seq)
                        SELECT id, account_type, balance, ledger FROM calc WHERE balance <> ledger""")
                .param("run", runId)
                .query((rs, i) -> Map.<String, Object>of("accountId", rs.getLong(1), "type", rs.getString(2),
                        "balance", rs.getBigDecimal(3), "ledger", rs.getBigDecimal(4)))
                .list();
        out.add(check("ACCOUNT_BALANCE_EQ_LEDGER", BigDecimal.ZERO, BigDecimal.valueOf(drift.size()),
                drift.isEmpty() ? Map.of() : Map.of("mismatches", drift)));
        return out;
    }

    /**
     * Bank statement total for the run's payouts vs. payouts we consider CONFIRMED.
     */
    public CheckResult reconcileBankStatement(LocalDate settlementDate, BigDecimal statementTotal, String fileRef) {
        Long runId = jdbc.sql("SELECT id FROM settlement_runs WHERE settlement_date = :d").param("d", settlementDate)
                .query(Long.class).optional()
                .orElseThrow(() -> ApiException.notFound("RUN_NOT_FOUND", "No settlement run for " + settlementDate));
        BigDecimal confirmed = amount("""
                SELECT COALESCE(SUM(p.amount), 0) FROM payouts p
                  JOIN merchant_settlements ms ON ms.id = p.merchant_settlement_id
                 WHERE ms.run_id = :run AND p.status = 'CONFIRMED'""", runId);
        CheckResult r = check("BANK_FILE_MATCH", confirmed, statementTotal,
                Map.of("fileRef", fileRef == null ? "" : fileRef));
        writeTxTemplate.executeWithoutResult(s -> save(runId, r));
        return r;
    }

    public List<CheckResult> reports(long runId) {
        return jdbc.sql("""
                        SELECT check_name, expected_amount, actual_amount, passed, details::text
                          FROM reconciliation_reports WHERE run_id = :run ORDER BY id""")
                .param("run", runId)
                .query((rs, i) -> new CheckResult(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                        rs.getBoolean(4), rs.getString(5) == null ? Map.of() : jsonMapper.readValue(rs.getString(5), Map.class)))
                .list();
    }

    private BigDecimal amount(String sql, long runId) {
        return jdbc.sql(sql).param("run", runId).query(BigDecimal.class).single();
    }

    private static CheckResult check(String name, BigDecimal expected, BigDecimal actual, Map<String, Object> details) {
        return new CheckResult(name, expected, actual, expected.compareTo(actual) == 0, details);
    }

    private void save(long runId, CheckResult r) {
        jdbc.sql("""
                        INSERT INTO reconciliation_reports (run_id, check_name, expected_amount, actual_amount, passed, details)
                        VALUES (:run, :name, :exp, :act, :ok, CAST(:det AS jsonb))""")
                .param("run", runId).param("name", r.checkName()).param("exp", r.expected())
                .param("act", r.actual()).param("ok", r.passed()).param("det", jsonMapper.writeValueAsString(r.details()))
                .update();
    }
}
