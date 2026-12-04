package com.example.mfs.settlement;

import com.example.mfs.common.Sql;
import com.example.mfs.config.MfsProperties;
import com.example.mfs.settlement.data.CheckResult;
import com.example.mfs.settlement.data.Result;
import com.example.mfs.settlement.data.RunSummary;
import com.example.mfs.settlement.data.SettlementRun;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Daily run: fix the cutoff, settle each candidate merchant and each candidate agent (cash-out
 * charge distribution) in its own transaction (mfs.settlement.parallelism at a time), finalize
 * counters, reconcile.
 * Re-running a date reuses the original cutoff and only does the work that is still missing.
 * What a merchant has already been settled for is recorded by its settlements' ledger_seq
 * ranges (see MerchantSettler); transactions themselves are never updated.
 */
@Slf4j
@Service
public class SettlementService {

    static final RowMapper<SettlementRun> RUN_MAPPER = (rs, i) -> new SettlementRun(
            rs.getLong("id"), rs.getObject("settlement_date", LocalDate.class), Sql.odt(rs, "cutoff_at"),
            rs.getString("status"), rs.getInt("merchants_total"), rs.getInt("merchants_done"), rs.getInt("merchants_failed"), rs.getBigDecimal("gross_total"),
            rs.getBigDecimal("net_total"), rs.getInt("agents_done"), rs.getInt("agents_failed"),
            rs.getBigDecimal("agent_charge_total"), Sql.odt(rs, "started_at"), Sql.odt(rs, "completed_at"));

    private final JdbcClient jdbc;
    private final TransactionTemplate transactionTemplate;
    private final MerchantSettler merchantSettler;
    private final AgentSettler agentSettler;
    private final ReconciliationService reconciliationService;
    private final MfsProperties props;

    public SettlementService(
            JdbcClient jdbc,
            TransactionTemplate transactionTemplate,
            MerchantSettler merchantSettler,
            AgentSettler agentSettler,
            ReconciliationService reconciliationService,
            MfsProperties props
    ) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.merchantSettler = merchantSettler;
        this.agentSettler = agentSettler;
        this.reconciliationService = reconciliationService;
        this.props = props;
    }

    public Optional<SettlementRun> findRun(LocalDate date) {
        return jdbc.sql("SELECT * FROM settlement_runs WHERE settlement_date = :d")
                .param("d", date).query(RUN_MAPPER).optional();
    }

    public RunSummary run(LocalDate date) {
        SettlementRun run = transactionTemplate.execute(_ -> startOrResume(date));
        if ("COMPLETED".equals(run.status())) {
            log.info("Settlement {} already completed, nothing to do", date);
            return new RunSummary(run, Map.of(), Map.of(), List.of(), List.of());
        }

        // 1. Candidates: merchants whose pending buckets hold money (unsettled sales, refunds,
        //    carried HELD debt), plus merchants with recent settleable rows (catches sets that net
        //    to zero). Only a hint: the settler finds the exact rows under its locks, and a
        //    merchant that is not picked up keeps its rows for a later run.
        List<Long> merchantCandidates = jdbc.sql("""
                        SELECT merchant_id FROM accounts
                         WHERE account_type = 'MERCHANT_PENDING' AND bucket_no IS NOT NULL
                         GROUP BY merchant_id HAVING SUM(balance) <> 0
                        UNION
                        SELECT DISTINCT merchant_id FROM transactions
                         WHERE txn_type IN ('P2M', 'REFUND') AND status IN ('SUCCESS', 'REVERSED')
                           AND id >= uuidv7_floor(CAST(:cutoff AS timestamptz) - INTERVAL '2 days')
                           AND id < uuidv7_floor(:cutoff)
                        ORDER BY 1""")
                .param("cutoff", run.cutoffAt())
                .query(Long.class).list();
        // Agents holding undistributed cash-out charges, plus agents with recent cash-outs.
        List<Long> agentCandidates = jdbc.sql("""
                        SELECT agent_id FROM accounts
                         WHERE account_type = 'AGENT_FEE_PENDING' AND balance <> 0
                        UNION
                        SELECT DISTINCT agent_id FROM transactions
                         WHERE txn_type = 'CASH_OUT' AND status IN ('SUCCESS', 'REVERSED')
                           AND id >= uuidv7_floor(CAST(:cutoff AS timestamptz) - INTERVAL '2 days')
                           AND id < uuidv7_floor(:cutoff)
                        ORDER BY 1""")
                .param("cutoff", run.cutoffAt())
                .query(Long.class).list();

        // 2. One transaction per merchant / agent, several at a time; a failure only affects that
        //    merchant / agent. Fee / tax / clearing accounts are bucketed by owner id, so workers
        //    rarely wait on each other.
        Map<Result, Integer> merchantOutcomes = new EnumMap<>(Result.class);
        Map<Result, Integer> agentOutcomes = new EnumMap<>(Result.class);
        List<String> failures = new ArrayList<>();
        int merchantFailures;
        int parallelism = Math.max(1, props.settlement().parallelism());
        try (ExecutorService pool = Executors.newFixedThreadPool(parallelism,
                Thread.ofPlatform().name("settle-" + date + "-", 0).factory())) {
            List<Future<Result>> merchantFutures = merchantCandidates.stream()
                    .map(merchantId -> pool.submit(() -> merchantSettler.settle(run, merchantId).result()))
                    .toList();
            List<Future<Result>> agentFutures = agentCandidates.stream()
                    .map(agentId -> pool.submit(() -> agentSettler.settle(run, agentId).result()))
                    .toList();
            merchantFailures = collect(date, "merchant", merchantCandidates, merchantFutures, merchantOutcomes, failures, pool);
            collect(date, "agent", agentCandidates, agentFutures, agentOutcomes, failures, pool);
        }
        int failedMerchants = merchantFailures;
        int failedAgents = failures.size() - merchantFailures;

        // 3. Counters are recomputed from merchant_settlements, so concurrent / repeated runs stay correct.
        transactionTemplate.executeWithoutResult(s -> jdbc.sql("""
                        UPDATE settlement_runs r
                           SET merchants_done     = agg.done,
                               merchants_failed   = :failed,
                               merchants_total    = agg.done + :failed,
                               gross_total        = agg.gross,
                               net_total          = agg.net,
                               agents_done        = ag.done,
                               agents_failed      = :agentsFailed,
                               agent_charge_total = ag.charge,
                               status             = CASE WHEN :failed + :agentsFailed > 0 THEN 'PARTIAL' ELSE 'COMPLETED' END,
                               completed_at       = now()
                          FROM (SELECT COUNT(*) AS done,
                                       COALESCE(SUM(gross_amount) FILTER (WHERE status <> 'HELD'), 0) AS gross,
                                       COALESCE(SUM(net_amount)   FILTER (WHERE status <> 'HELD'), 0) AS net
                                  FROM merchant_settlements WHERE run_id = :run) agg,
                               (SELECT COUNT(*) AS done, COALESCE(SUM(charge_amount), 0) AS charge
                                  FROM agent_settlements WHERE run_id = :run) ag
                         WHERE r.id = :run""")
                .param("failed", failedMerchants).param("agentsFailed", failedAgents)
                .param("run", run.id()).update());

        // 4. Reconcile; a failed check marks the run FAILED for operator attention.
        List<CheckResult> checks = reconciliationService.reconcileRun(run.id());
        if (checks.stream().anyMatch(c -> !c.passed())) {
            log.error("Settlement {} reconciliation failed: {}", date, checks);
            transactionTemplate.executeWithoutResult(s -> jdbc.sql("UPDATE settlement_runs SET status = 'FAILED' WHERE id = :id")
                    .param("id", run.id()).update());
        }
        SettlementRun finished = findRun(date).orElseThrow();
        log.info("Settlement {} finished: status={} merchants={} agents={} failures={}", date, finished.status(),
                merchantOutcomes, agentOutcomes, failures.size());
        return new RunSummary(finished, merchantOutcomes, agentOutcomes, failures, checks);
    }

    /**
     * Waits for the futures, tallies results and records failures as "kind id: message".
     * Returns the number of failures.
     */
    private static int collect(LocalDate date, String kind, List<Long> ids, List<Future<Result>> futures,
                               Map<Result, Integer> outcomes, List<String> failures, ExecutorService pool) {
        int failed = 0;
        for (int i = 0; i < futures.size(); i++) {
            long id = ids.get(i);
            try {
                outcomes.merge(futures.get(i).get(), 1, Integer::sum);
            } catch (ExecutionException e) {
                log.error("Settlement {} failed for {} {}", date, kind, id, e.getCause());
                failures.add(kind + " " + id + ": " + e.getCause().getMessage());
                failed++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pool.shutdownNow();
                throw new IllegalStateException("Settlement " + date + " interrupted", e);
            }
        }
        return failed;
    }

    /**
     * Step 0. One row per date. The cutoff is fixed on first creation and reused by every rerun.
     */
    private SettlementRun startOrResume(LocalDate date) {
        jdbc.sql("""
                        INSERT INTO settlement_runs (settlement_date, cutoff_at)
                        VALUES (:d, now() - make_interval(secs => :lag))
                        ON CONFLICT (settlement_date) DO NOTHING""")
                .param("d", date).param("lag", props.settlement().safetyLag().toSeconds()).update();
        SettlementRun run = jdbc.sql("SELECT * FROM settlement_runs WHERE settlement_date = :d FOR UPDATE")
                .param("d", date).query(RUN_MAPPER).single();
        if (!"COMPLETED".equals(run.status())) {
            jdbc.sql("UPDATE settlement_runs SET status = 'RUNNING', completed_at = NULL WHERE id = :id")
                    .param("id", run.id()).update();
        }
        return run;
    }
}
