package com.example.mfs.settlement;

import com.example.mfs.common.Sql;
import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.config.MfsProperties;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.LedgerService;
import com.example.mfs.ledger.data.Leg;
import com.example.mfs.outbox.OutboxRepository;
import com.example.mfs.settlement.data.AgentCursor;
import com.example.mfs.settlement.data.AgentOutcome;
import com.example.mfs.settlement.data.AgentTotal;
import com.example.mfs.settlement.data.Locked;
import com.example.mfs.settlement.data.SettlementRun;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.example.mfs.ledger.LedgerService.SRC_SETTLEMENT;
import static com.example.mfs.ledger.data.AccountType.AGENT_FEE_PENDING;
import static com.example.mfs.ledger.data.AccountType.AGENT_WALLET;
import static com.example.mfs.ledger.data.AccountType.FEE_REVENUE;
import static com.example.mfs.settlement.data.Result.ALREADY_SETTLED;
import static com.example.mfs.settlement.data.Result.NOTHING_TO_SETTLE;
import static com.example.mfs.settlement.data.Result.POSTED;
import static java.math.BigDecimal.ZERO;

/**
 * Distributes one agent's cash-out charges for one run, in one DB transaction:
 * D AGENT_FEE_PENDING (charges), C AGENT_WALLET (agent commission), C FEE_REVENUE bucket (system share).
 * Agents settle T+0: everything created before the run cutoff.
 * <p>
 * Same range mechanism as {@link MerchantSettler}: a settlement covers the agent's successful
 * CASH_OUT rows with {@code from_seq < ledger_seq <= to_seq}. A CASH_OUT draws its ledger_seq while
 * holding the agent's AGENT_FEE_PENDING lock ({@code trg_txn_assign_seq}); this class takes that lock
 * first, so every row it reads is final and later rows get larger ledger_seq values. The database
 * rejects gaps ({@code trg_as_contiguous}) and overlaps (EXCLUDE), and under the lock the pending
 * account must hold exactly the charges of the rows after the last range.
 * <p>
 * The commission of each row was fixed when the cash-out happened, so a fee-rule change never
 * alters what an already-made cash-out pays out. Charges are never negative, so there is no HELD.
 */
@Component
public class AgentSettler {

    private static final String SETTLEABLE = """
            agent_id = :a AND txn_type = 'CASH_OUT' AND status IN ('SUCCESS', 'REVERSED')
               AND ledger_seq > :from AND id >= uuidv7_floor(:scan)""";

    private final TransactionTemplate transactionTemplate;
    private final JdbcClient jdbc;
    private final AccountRepository accountRepository;
    private final LedgerService ledgerService;
    private final OutboxRepository outboxRepository;
    private final UuidV7Generator uuidV7Generator;
    private final MfsProperties props;

    public AgentSettler(
            TransactionTemplate transactionTemplate,
            JdbcClient jdbc,
            AccountRepository accountRepository,
            LedgerService ledgerService,
            OutboxRepository outboxRepository,
            UuidV7Generator uuidV7Generator,
            MfsProperties props
    ) {
        this.transactionTemplate = transactionTemplate;
        this.jdbc = jdbc;
        this.accountRepository = accountRepository;
        this.ledgerService = ledgerService;
        this.outboxRepository = outboxRepository;
        this.uuidV7Generator = uuidV7Generator;
        this.props = props;
    }

    public AgentOutcome settle(SettlementRun run, long agentId) {
        return transactionTemplate.execute(_ -> doSettle(run, agentId));
    }

    private AgentOutcome doSettle(SettlementRun run, long agentId) {
        String cur = props.currency();
        OffsetDateTime cutoff = run.cutoffAt();

        // a. Barrier: lock the agent's fee-pending account. The wallet is locked in the same statement,
        //    in id order, because a cash-out holds both (wallet first, lower id): locking pending first
        //    and the wallet later in the posting could deadlock against it.
        List<Locked> locked = jdbc.sql("""
                        SELECT id, account_type, balance FROM accounts
                         WHERE agent_id = :a AND account_type IN ('AGENT_WALLET', 'AGENT_FEE_PENDING') AND currency = :cur
                         ORDER BY id FOR UPDATE""")
                .param("a", agentId).param("cur", cur)
                .query((rs, _) -> new Locked(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3))).list();
        Locked pending = locked.stream().filter(l -> AGENT_FEE_PENDING.equals(l.type())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Agent " + agentId + " has no AGENT_FEE_PENDING account"));
        Locked wallet = locked.stream().filter(l -> AGENT_WALLET.equals(l.type())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Agent " + agentId + " has no AGENT_WALLET account"));

        Optional<UUID> existing = jdbc.sql("SELECT id FROM agent_settlements WHERE agent_id = :a AND settlement_date = :d")
                .param("a", agentId).param("d", run.settlementDate()).query(UUID.class).optional();
        if (existing.isPresent()) {
            return new AgentOutcome(ALREADY_SETTLED, existing.get(), null, null, null);
        }

        // b. Where the last range ended; its cutoff minus a day bounds the ids still to read.
        Optional<AgentCursor> last = jdbc.sql("""
                        SELECT to_seq, cutoff_at FROM agent_settlements
                         WHERE agent_id = :a ORDER BY to_seq DESC LIMIT 1""")
                .param("a", agentId)
                .query((rs, _) -> new AgentCursor(rs.getLong(1), Sql.odt(rs, "cutoff_at"))).optional();
        long fromSeq = last.map(AgentCursor::toSeq).orElse(0L);
        OffsetDateTime scanFrom = last.map(AgentCursor::cutoffAt)
                .orElseGet(() -> jdbc.sql("SELECT created_at FROM agents WHERE id = :a").param("a", agentId)
                        .query(OffsetDateTime.class).single())
                .minusDays(1);

        // c. Range end: the last cash-out created before the cutoff.
        long toSeq = jdbc.sql("SELECT COALESCE(MAX(ledger_seq), :from) FROM transactions WHERE " + SETTLEABLE
                        + " AND id < uuidv7_floor(:cutoff)")
                .param("a", agentId).param("from", fromSeq).param("scan", scanFrom).param("cutoff", cutoff)
                .query(Long.class).single();

        // d. Everything after fromSeq, split into due (<= toSeq) and not yet due.
        List<AgentTotal> all = jdbc.sql("SELECT ledger_seq <= :to AS due, COUNT(*), COALESCE(SUM(amount), 0),"
                        + " COALESCE(SUM(fee_amount), 0), COALESCE(SUM(agent_commission), 0)"
                        + " FROM transactions WHERE " + SETTLEABLE + " GROUP BY 1")
                .param("a", agentId).param("from", fromSeq).param("scan", scanFrom).param("to", toSeq)
                .query((rs, _) -> new AgentTotal(rs.getBoolean(1), rs.getLong(2), rs.getBigDecimal(3),
                        rs.getBigDecimal(4), rs.getBigDecimal(5)))
                .list();

        // e. Self-check under the lock.
        BigDecimal unsettled = all.stream().map(AgentTotal::charge).reduce(ZERO, BigDecimal::add);
        if (unsettled.compareTo(pending.balance()) != 0) {
            throw new IllegalStateException("Agent " + agentId + ": AGENT_FEE_PENDING holds " + pending.balance()
                    + " but cash-outs after ledger_seq " + fromSeq + " charged " + unsettled);
        }
        if (toSeq == fromSeq) {
            return AgentOutcome.of(NOTHING_TO_SETTLE);
        }

        AgentTotal due = all.stream().filter(AgentTotal::due).findFirst().orElseThrow();
        BigDecimal system = due.charge().subtract(due.commission());

        // f. Record the range.
        UUID asId = uuidV7Generator.nextId();
        int inserted = jdbc.sql("""
                        INSERT INTO agent_settlements (id, run_id, agent_id, settlement_date, txn_count, cash_out_amount,
                                    charge_amount, agent_commission, system_amount, from_seq, to_seq, cutoff_at, scan_from)
                        VALUES (:id, :run, :a, :d, :n, :amt, :charge, :comm, :sys, :from, :to, :cutoff, :scan)
                        ON CONFLICT (agent_id, settlement_date) DO NOTHING""")
                .param("id", asId).param("run", run.id()).param("a", agentId).param("d", run.settlementDate())
                .param("n", Math.toIntExact(due.rows())).param("amt", due.amount()).param("charge", due.charge())
                .param("comm", due.commission()).param("sys", system)
                .param("from", fromSeq).param("to", toSeq).param("cutoff", cutoff).param("scan", scanFrom)
                .update();
        if (inserted == 0) {
            return AgentOutcome.of(ALREADY_SETTLED);
        }

        // g. Ledger: pending -> agent commission + system revenue. All zero if every cash-out was free.
        if (due.charge().signum() > 0) {
            ledgerService.post(SRC_SETTLEMENT, asId, null, List.of(
                    Leg.debit(pending.id(), due.charge()),
                    Leg.credit(wallet.id(), due.commission()),
                    Leg.credit(accountRepository.systemBucket(FEE_REVENUE, cur, agentId), system)));
        }

        // h. Event.
        outboxRepository.append("SETTLEMENT", asId, "AGENT_SETTLEMENT_POSTED", Map.of(
                "settlementId", asId, "agentId", agentId, "settlementDate", run.settlementDate().toString(),
                "fromSeq", fromSeq, "toSeq", toSeq, "txnCount", due.rows(),
                "chargeAmount", due.charge(), "agentCommission", due.commission(), "systemAmount", system));
        return new AgentOutcome(POSTED, asId, due.charge(), due.commission(), system);
    }
}
