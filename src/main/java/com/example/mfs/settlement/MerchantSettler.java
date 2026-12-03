package com.example.mfs.settlement;

import com.example.mfs.common.Sql;
import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.config.MfsProperties;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.LedgerService;
import com.example.mfs.ledger.data.AccountType;
import com.example.mfs.ledger.data.Leg;
import com.example.mfs.onboarding.MerchantRepository;
import com.example.mfs.onboarding.data.Merchant;
import com.example.mfs.outbox.OutboxRepository;
import com.example.mfs.payout.PayoutService;
import com.example.mfs.settlement.data.Breakdown;
import com.example.mfs.settlement.data.BucketTotal;
import com.example.mfs.settlement.data.FeeRule;
import com.example.mfs.settlement.data.MerchantOutcome;
import com.example.mfs.settlement.data.SettlementRun;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.example.mfs.settlement.data.Result.ALREADY_SETTLED;
import static com.example.mfs.settlement.data.Result.HELD;
import static com.example.mfs.settlement.data.Result.NOTHING_TO_SETTLE;
import static com.example.mfs.settlement.data.Result.POSTED;

/**
 * Settles one merchant for one run, in one DB transaction. Safe to call repeatedly, and safe to
 * call for different merchants concurrently (shared system accounts are bucketed by merchant).
 * <p>
 * Settlement never writes to {@code transactions}. A settlement covers the merchant's settleable
 * rows (successful P2M / REFUND) with {@code from_seq < ledger_seq <= to_seq}; the next one
 * starts at this {@code to_seq}. Why no row can be missed or covered twice:
 * <ol>
 *   <li>The database draws a transaction's {@code ledger_seq} only while the inserting transaction
 *       holds a lock on one of the merchant's pending buckets, kept until commit
 *       ({@code trg_txn_assign_seq}).</li>
 *   <li>This class first locks <em>all</em> of the merchant's pending buckets. That waits for every
 *       in-flight payment / refund of the merchant and blocks new ones until commit, so every row
 *       it reads is final, and any row inserted later gets a larger {@code ledger_seq} than
 *       anything settled here ({@code ledger_seq} is CACHE 1).</li>
 *   <li>The database rejects overlapping ranges (EXCLUDE) and gaps ({@code trg_ms_contiguous}).</li>
 *   <li>Under the same locks, the pending buckets must hold exactly the net of the merchant's rows
 *       after its last range. Any mismatch (a row the query couldn't see, a manual balance edit)
 *       fails this merchant instead of settling a wrong amount.</li>
 * </ol>
 * The price: payments to this merchant wait while its settlement transaction runs.
 */
@Component
public class MerchantSettler {

    /**
     * Totals over the due buckets.
     */
    private record Totals(BigDecimal gross, int sales, BigDecimal refund, int rows) {
        static Totals of(List<BucketTotal> buckets) {
            BigDecimal gross = BigDecimal.ZERO;
            BigDecimal refund = BigDecimal.ZERO;
            long sales = 0;
            long rows = 0;
            for (BucketTotal b : buckets) {
                gross = gross.add(b.sales());
                refund = refund.add(b.refunds());
                sales += b.saleCount();
                rows += b.rows();
            }
            return new Totals(gross, Math.toIntExact(sales), refund, Math.toIntExact(rows));
        }
    }

    private record Cursor(long toSeq, OffsetDateTime cutoffAt) {
    }

    /**
     * Matches the predicate of idx_txn_settleable, so these reads are index-only.
     */
    private static final String SETTLEABLE = """
            merchant_id = :m AND txn_type IN ('P2M', 'REFUND') AND status IN ('SUCCESS', 'REVERSED')
               AND ledger_seq > :from AND id >= uuidv7_floor(:scan)""";

    private final TransactionTemplate transactionTemplate;
    private final JdbcClient jdbc;
    private final MerchantRepository merchantRepository;
    private final AccountRepository accountRepository;
    private final LedgerService ledgerService;
    private final PayoutService payoutService;
    private final OutboxRepository outboxRepository;
    private final UuidV7Generator uuidV7Generator;
    private final MfsProperties props;

    public MerchantSettler(
            TransactionTemplate transactionTemplate,
            JdbcClient jdbc,
            MerchantRepository merchantRepository,
            AccountRepository accountRepository,
            LedgerService ledgerService,
            PayoutService payoutService,
            OutboxRepository outboxRepository,
            UuidV7Generator uuidV7Generator,
            MfsProperties props
    ) {
        this.transactionTemplate = transactionTemplate;
        this.jdbc = jdbc;
        this.merchantRepository = merchantRepository;
        this.accountRepository = accountRepository;
        this.ledgerService = ledgerService;
        this.payoutService = payoutService;
        this.outboxRepository = outboxRepository;
        this.uuidV7Generator = uuidV7Generator;
        this.props = props;
    }

    /**
     * Business-day boundary for the merchant's cycle: T+0 settles up to the run cutoff;
     * T+n settles everything created before the start of (settlement_date - (n-1)) in the
     * configured zone. Never later than the run cutoff.
     */
    OffsetDateTime merchantCutoff(SettlementRun run, Merchant m) {
        if (m.cycleDays() == 0) {
            return run.cutoffAt();
        }
        OffsetDateTime boundary = run.settlementDate().minusDays(m.cycleDays() - 1L)
                .atStartOfDay(props.zone()).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
        return boundary.isBefore(run.cutoffAt()) ? boundary : run.cutoffAt();
    }

    public MerchantOutcome settle(SettlementRun run, long merchantId) {
        return transactionTemplate.execute(_ -> doSettle(run, merchantId));
    }

    private MerchantOutcome doSettle(SettlementRun run, long merchantId) {
        Merchant merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new IllegalStateException("Unknown merchant " + merchantId));
        OffsetDateTime cutoff = merchantCutoff(run, merchant);

        // a. Barrier: lock every pending bucket of the merchant (id order, like payments).
        BigDecimal pending = jdbc.sql("""
                        SELECT balance FROM accounts
                         WHERE merchant_id = :m AND account_type = 'MERCHANT_PENDING' AND bucket_no IS NOT NULL
                         ORDER BY id FOR UPDATE""")
                .param("m", merchantId).query(BigDecimal.class).list().stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        Optional<UUID> existing = jdbc.sql("SELECT id FROM merchant_settlements WHERE merchant_id = :m AND settlement_date = :d")
                .param("m", merchantId).param("d", run.settlementDate()).query(UUID.class).optional();
        if (existing.isPresent()) {
            return new MerchantOutcome(ALREADY_SETTLED, existing.get(), null, null);
        }

        // b. Where the last range ended. Rows after it were either newer than its cutoff or
        //    inserted after it ran, so its cutoff (minus a day of margin for clock skew) bounds
        //    their ids and prunes older partitions. If the margin were ever wrong, step e fails.
        Optional<Cursor> last = jdbc.sql("""
                        SELECT to_seq, cutoff_at FROM merchant_settlements
                         WHERE merchant_id = :m AND status <> 'HELD' ORDER BY to_seq DESC LIMIT 1""")
                .param("m", merchantId)
                .query((rs, _) -> new Cursor(rs.getLong(1), Sql.odt(rs, "cutoff_at"))).optional();
        long fromSeq = last.map(Cursor::toSeq).orElse(0L);
        OffsetDateTime scanFrom = last.map(Cursor::cutoffAt)
                .orElseGet(() -> jdbc.sql("SELECT created_at FROM merchants WHERE id = :m").param("m", merchantId)
                        .query(OffsetDateTime.class).single())
                .minusDays(1);

        // c. Range end: the last row created before the merchant's cutoff (fromSeq if none).
        long toSeq = jdbc.sql("SELECT COALESCE(MAX(ledger_seq), :from) FROM transactions WHERE " + SETTLEABLE
                        + " AND id < uuidv7_floor(:cutoff)")
                .param("m", merchantId).param("from", fromSeq).param("scan", scanFrom).param("cutoff", cutoff)
                .query(Long.class).single();

        // d. Everything after fromSeq, per bucket, split into due (<= toSeq) and not yet due.
        List<BucketTotal> all = jdbc.sql("SELECT"
                        + " CASE txn_type WHEN 'P2M' THEN payee_account_id ELSE payer_account_id END AS bucket,"
                        + " ledger_seq <= :to AS due,"
                        + " COALESCE(SUM(amount) FILTER (WHERE txn_type = 'P2M'), 0) AS sales,"
                        + " COUNT(*) FILTER (WHERE txn_type = 'P2M') AS sale_count,"
                        + " COALESCE(SUM(amount) FILTER (WHERE txn_type = 'REFUND'), 0) AS refunds,"
                        + " COUNT(*) AS n,"
                        + " COUNT(*) FILTER (WHERE txn_type NOT IN ('P2M', 'REFUND')) AS unexpected"
                        + " FROM transactions WHERE " + SETTLEABLE + " GROUP BY 1, 2")
                .param("m", merchantId).param("from", fromSeq).param("scan", scanFrom)
                .param("to", toSeq)
                .query((rs, _) -> bucketTotal(rs))
                .list();

        // e. Self-check under the locks: the buckets hold exactly the rows after the last range.
        BigDecimal unsettled = all.stream().map(BucketTotal::net).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (unsettled.compareTo(pending) != 0 || all.stream().anyMatch(b -> b.unexpected() > 0)) {
            throw new IllegalStateException("Merchant " + merchantId + ": pending buckets hold " + pending
                    + " but transactions after ledger_seq " + fromSeq + " net to " + unsettled);
        }
        if (toSeq == fromSeq) {
            return new MerchantOutcome(NOTHING_TO_SETTLE, null, null, null);
        }

        // f. Fees on the due rows.
        List<BucketTotal> due = all.stream().filter(BucketTotal::due).toList();
        Totals t = Totals.of(due);
        FeeRule rule = feeRule(merchantId, run);
        Breakdown b = FeeCalculator.compute(t.gross(), t.sales(), t.refund(), rule, merchant.reserveBps());

        // g. Negative net: record the HELD day, post nothing. The range is not consumed, so the
        //    debt is netted against the next run's sales.
        UUID msId = uuidV7Generator.nextId();
        if (b.negative()) {
            if (!insertSettlement(msId, run, merchantId, t, b, rule, fromSeq, toSeq, cutoff, scanFrom, "HELD")) {
                return new MerchantOutcome(ALREADY_SETTLED, null, null, null);
            }
            outboxRepository.append("SETTLEMENT", msId, "SETTLEMENT_HELD", Map.of(
                    "settlementId", msId, "merchantId", merchantId, "settlementDate", run.settlementDate().toString(),
                    "netAmount", b.net()));
            return new MerchantOutcome(HELD, msId, b, null);
        }

        // h. Record the range.
        if (!insertSettlement(msId, run, merchantId, t, b, rule, fromSeq, toSeq, cutoff, scanFrom, "POSTED")) {
            return new MerchantOutcome(ALREADY_SETTLED, null, null, null);
        }

        // i. Ledger: drain buckets -> available / fee / tax / reserve.
        String cur = props.currency();
        List<Leg> legs = new ArrayList<>();
        for (BucketTotal bt : due) {
            BigDecimal net = bt.net();
            if (net.signum() > 0) {
                legs.add(Leg.debit(bt.bucket(), net));
            } else if (net.signum() < 0) {
                legs.add(Leg.credit(bt.bucket(), net.negate()));   // bucket held more refunds than sales
            }
        }
        long available = accountRepository.merchantAccount(merchantId, AccountType.MERCHANT_AVAILABLE, cur).id();
        legs.add(Leg.credit(available, b.net()));
        legs.add(Leg.credit(accountRepository.systemBucket(AccountType.FEE_REVENUE, cur, merchantId), b.fee()));
        legs.add(Leg.credit(accountRepository.systemBucket(AccountType.TAX_PAYABLE, cur, merchantId), b.tax()));
        legs.add(Leg.credit(accountRepository.merchantAccount(merchantId, AccountType.MERCHANT_RESERVE, cur).id(), b.reserve()));
        // All legs can be zero (e.g. a sale fully refunded within the same bucket, no fees).
        if (legs.stream().anyMatch(l -> l.amount().signum() != 0)) {
            ledgerService.post(LedgerService.SRC_SETTLEMENT, msId, null, legs);
        }

        // j. Sweep MERCHANT_AVAILABLE (including carried-over amounts) into a payout if eligible.
        UUID payoutId = payoutService.sweepIfEligible(merchant, msId, available).orElse(null);

        // k. Event.
        outboxRepository.append("SETTLEMENT", msId, "SETTLEMENT_POSTED", Map.ofEntries(
                Map.entry("settlementId", msId), Map.entry("merchantId", merchantId),
                Map.entry("settlementDate", run.settlementDate().toString()),
                Map.entry("fromSeq", fromSeq), Map.entry("toSeq", toSeq), Map.entry("txnCount", t.rows()),
                Map.entry("grossAmount", b.gross()), Map.entry("refundAmount", b.refund()),
                Map.entry("feeAmount", b.fee()), Map.entry("taxAmount", b.tax()),
                Map.entry("reserveAmount", b.reserve()), Map.entry("netAmount", b.net())));
        return new MerchantOutcome(POSTED, msId, b, payoutId);
    }

    private static BucketTotal bucketTotal(ResultSet rs) throws SQLException {
        return new BucketTotal(rs.getLong("bucket"), rs.getBoolean("due"), rs.getBigDecimal("sales"),
                rs.getLong("sale_count"), rs.getBigDecimal("refunds"), rs.getLong("n"), rs.getLong("unexpected"));
    }

    private FeeRule feeRule(long merchantId, SettlementRun run) {
        return jdbc.sql("""
                        SELECT id, mdr_bps, fixed_fee, tax_bps FROM merchant_fee_rules
                         WHERE merchant_id = :m AND effective_from <= :d AND (effective_to IS NULL OR effective_to > :d)""")
                .param("m", merchantId).param("d", run.settlementDate())
                .query((rs, i) -> new FeeRule(rs.getLong(1), rs.getInt(2), rs.getBigDecimal(3), rs.getInt(4)))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "No fee rule in force for merchant " + merchantId + " on " + run.settlementDate()));
    }

    /**
     * False if a row for (merchant, date) already exists (concurrent / repeated run).
     */
    private boolean insertSettlement(UUID id, SettlementRun run, long merchantId, Totals t, Breakdown b, FeeRule rule,
                                     long fromSeq, long toSeq, OffsetDateTime cutoff, OffsetDateTime scanFrom,
                                     String status) {
        return jdbc.sql("""
                        INSERT INTO merchant_settlements (id, run_id, merchant_id, settlement_date, txn_count, gross_amount,
                                    refund_amount, fee_amount, tax_amount, reserve_amount, net_amount, fee_rule_id,
                                    from_seq, to_seq, cutoff_at, scan_from, status)
                        VALUES (:id, :run, :m, :d, :n, :g, :r, :f, :t, :res, :net, :rule,
                                :from, :to, :cutoff, :scan, :s)
                        ON CONFLICT (merchant_id, settlement_date) DO NOTHING""")
                .param("id", id).param("run", run.id()).param("m", merchantId).param("d", run.settlementDate())
                .param("n", t.rows()).param("g", b.gross()).param("r", b.refund()).param("f", b.fee())
                .param("t", b.tax()).param("res", b.reserve()).param("net", b.net()).param("rule", rule.id())
                .param("from", fromSeq).param("to", toSeq).param("cutoff", cutoff).param("scan", scanFrom)
                .param("s", status)
                .update() == 1;
    }
}
