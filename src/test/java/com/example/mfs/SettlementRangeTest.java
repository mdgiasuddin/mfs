package com.example.mfs;

import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import com.example.mfs.payment.data.P2mRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.settlement.SettlementService;
import com.example.mfs.settlement.data.CheckResult;
import com.example.mfs.settlement.data.RunSummary;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static com.example.mfs.settlement.data.Result.POSTED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Settlement by ledger_seq ranges: nothing is missed, nothing is settled twice, transactions are never written.
 */
class SettlementRangeTest extends IntegrationTest {

    @Autowired
    SettlementService settlementService;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    UuidV7Generator uuidV7Generator;

    private PaymentResponse sale(CustomerResponse c, MerchantResponse m, String amount) {
        return paymentService.p2m(key(), new P2mRequest(c.customerId(), m.merchantCode(), amt(amount)));
    }

    private List<Map<String, Object>> ranges(long merchantId) {
        return jdbc.sql("""
                SELECT from_seq, to_seq, status FROM merchant_settlements
                 WHERE merchant_id = :m ORDER BY to_seq""").param("m", merchantId).query().listOfRows();
    }

    /**
     * The race the old watermark could lose: a payment that started before the cutoff commits during the run.
     */
    @Test
    void inFlightPaymentIsWaitedForAndSettled() throws Exception {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "1000000");
        sale(buyer, shop, "10.00");

        CountDownLatch inserted = new CountDownLatch(1);
        CompletableFuture<Void> slowPayment = CompletableFuture.runAsync(() -> transactionTemplate.executeWithoutResult(s -> {
            sale(buyer, shop, "25.00");          // joins this transaction: row + ledger written, not committed
            inserted.countDown();
            sleep(Duration.ofMillis(1500));
        }));
        assertThat(inserted.await(10, SECONDS)).isTrue();

        long started = System.nanoTime();
        RunSummary run = settlementService.run(today());   // cutoff is after the slow payment's id
        long waitedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
        slowPayment.get(10, SECONDS);

        assertThat(waitedMs).isGreaterThan(800);   // the settler waited on the bucket lock
        assertThat(run.outcomes()).containsEntry(POSTED, 1);
        assertThat(run.checks()).allMatch(CheckResult::passed);
        assertThat(settlementRowGross(shop.merchantId())).isEqualByComparingTo("35.00");
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        assertThat(unsettledRows(shop.merchantId())).isZero();
        assertLedgerConsistent();
    }

    /**
     * The other side of the barrier: while a settler holds the buckets, a new row (even one inserted
     * without locking first) blocks, and its ledger_seq is drawn after the lock, so it is larger than
     * anything the settler could have settled.
     */
    @Test
    void rowInsertedDuringSettlementGetsALargerSeq() throws Exception {
        CustomerResponse buyer = customer("100.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        long bucket = accountRepository.pendingBuckets(shop.merchantId(), "BDT").getFirst().id();

        CompletableFuture<Long> insert = new CompletableFuture<>();
        long seqWhileLocked = transactionTemplate.execute(s -> {
            jdbc.sql("""
                    SELECT id FROM accounts WHERE merchant_id = :m AND account_type = 'MERCHANT_PENDING'
                       AND bucket_no IS NOT NULL ORDER BY id FOR UPDATE""").param("m", shop.merchantId()).query().listOfRows();
            long seq = jdbc.sql("SELECT nextval('ledger_seq')").query(Long.class).single();
            CompletableFuture.runAsync(() -> {
                try {
                    insert.complete(jdbc.sql("""
                                       INSERT INTO transactions (id, txn_ref, txn_type, status, payer_account_id,
                                                                 payee_account_id, merchant_id, amount)
                                       VALUES (:id, 'RAW', 'P2M', 'SUCCESS', :wallet, :bucket, :m, 1)
                                    RETURNING ledger_seq""")
                            .param("id", uuidV7Generator.nextId()).param("wallet", buyer.walletAccountId())
                            .param("bucket", bucket).param("m", shop.merchantId())
                            .query(Long.class).single());
                } catch (RuntimeException e) {
                    insert.completeExceptionally(e);
                }
            });
            sleep(Duration.ofMillis(800));
            assertThat(insert).isNotDone();   // blocked on the bucket lock
            return seq;
        });

        assertThat(insert.get(10, SECONDS)).isGreaterThan(seqWhileLocked);
    }

    @Test
    void settlementNeverWritesTransactionsAndRangesChain() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 100, "0", 0, 0, "0");
        sale(buyer, shop, "100.00");
        sale(buyer, shop, "50.00");
        settlementService.run(today());
        sale(buyer, shop, "20.00");
        settlementService.run(today().plusDays(1));

        // xmax = 0: no row was updated or row-locked after insert
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transactions WHERE xmax <> 0").query(Long.class).single()).isZero();

        List<Map<String, Object>> r = ranges(shop.merchantId());
        assertThat(r).hasSize(2);
        assertThat(r.get(0).get("from_seq")).isEqualTo(0L);
        assertThat(r.get(1).get("from_seq")).isEqualTo(r.get(0).get("to_seq"));
        assertThat(jdbc.sql("SELECT txn_count FROM merchant_settlements WHERE merchant_id = :m ORDER BY to_seq")
                .param("m", shop.merchantId()).query(Integer.class).list()).containsExactly(2, 1);
        assertLedgerConsistent();
    }

    @Test
    void databaseRejectsGapsAndOverlaps() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "1000000");
        sale(buyer, shop, "10.00");
        settlementService.run(today());
        long to = (Long) ranges(shop.merchantId()).getFirst().get("to_seq");
        long runId = jdbc.sql("SELECT id FROM settlement_runs").query(Long.class).single();

        String insert = """
                INSERT INTO merchant_settlements (id, run_id, merchant_id, settlement_date, txn_count, gross_amount,
                            net_amount, from_seq, to_seq, cutoff_at, scan_from, status)
                VALUES (:id, :run, :m, CURRENT_DATE + 10, 1, 1, 1, :from, :to, now(), now(), 'POSTED')""";
        assertThatThrownBy(() -> jdbc.sql(insert).param("id", uuidV7Generator.nextId()).param("run", runId)
                .param("m", shop.merchantId()).param("from", to + 5).param("to", to + 9).update())
                .hasMessageContaining("must start at " + to);                 // gap
        assertThatThrownBy(() -> jdbc.sql(insert).param("id", uuidV7Generator.nextId()).param("run", runId)
                .param("m", shop.merchantId()).param("from", 0L).param("to", to + 9).update())
                .hasMessageContaining("must start at " + to);                 // overlap (also EXCLUDE)
        assertThatThrownBy(() -> jdbc.sql("UPDATE merchant_settlements SET to_seq = to_seq + 1").update())
                .hasMessageContaining("append-only");                         // ranges are immutable
    }

    @Test
    void settleableRowMustUseThatMerchantsPendingBucket() {
        CustomerResponse buyer = customer("100.00");
        CustomerResponse other = customer("0");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transactions (id, txn_ref, txn_type, status, payer_account_id, payee_account_id,
                                                  merchant_id, amount)
                        VALUES (:id, 'RAW', 'P2M', 'SUCCESS', :payer, :payee, :m, 1)""")
                .param("id", uuidV7Generator.nextId()).param("payer", buyer.walletAccountId())
                .param("payee", other.walletAccountId()).param("m", shop.merchantId()).update())
                .hasMessageContaining("must use a pending bucket of merchant");
    }

    @Test
    void pendingBalanceMismatchFailsTheMerchantInsteadOfSettling() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse good = merchant("T+0", 0, "0", 0, 0, "0");
        MerchantResponse broken = merchant("T+0", 0, "0", 0, 0, "0");
        sale(buyer, good, "10.00");
        sale(buyer, broken, "20.00");
        long bucket = accountRepository.pendingBuckets(broken.merchantId(), "BDT").getFirst().id();
        jdbc.sql("UPDATE accounts SET balance = balance + 5 WHERE id = :id").param("id", bucket).update();

        RunSummary run = settlementService.run(today());

        assertThat(run.outcomes()).containsEntry(POSTED, 1);
        assertThat(run.failures()).singleElement().asString().contains("pending buckets hold 25.00")
                .contains("net to 20.00");
        assertThat(run.run().status()).isEqualTo("PARTIAL");
        assertThat(ranges(broken.merchantId())).isEmpty();
        assertThat(pendingTotal(broken.merchantId())).isEqualByComparingTo("25.00");   // nothing moved
    }

    private BigDecimal settlementRowGross(long merchantId) {
        return jdbc.sql("SELECT gross_amount FROM merchant_settlements WHERE merchant_id = :m")
                .param("m", merchantId).query(BigDecimal.class).single();
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
