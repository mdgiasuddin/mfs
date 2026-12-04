package com.example.mfs;

import com.example.mfs.common.UuidV7Generator;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import com.example.mfs.payment.data.P2mRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.payment.data.RefundRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PartitioningTest extends IntegrationTest {

    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    UuidV7Generator uuidV7Generator;

    private static String dayPartition(String table, Instant at) {
        return table + "_" + LocalDate.ofInstant(at, ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    @Test
    void sqlFloorMatchesJavaLowerBound() {
        for (Instant at : new Instant[]{Instant.parse("2026-12-02T00:00:00Z"), Instant.parse("2026-12-02T18:00:00.123Z"),
                Instant.now()}) {
            UUID sql = jdbc.sql("SELECT uuidv7_floor(:t)").param("t", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
                    .query(UUID.class).single();
            assertThat(sql).isEqualTo(UuidV7Generator.lowerBound(at));
        }
    }

    @Test
    void transactionLandsInItsUtcDayPartitionAndIdLookupPrunes() {
        CustomerResponse buyer = customer("100.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        PaymentResponse sale = paymentService.p2m(key(), new P2mRequest(buyer.customerId(), shop.merchantCode(), amt("10")));
        Instant ts = UuidV7Generator.timestamp(sale.transactionId());

        assertThat(sale.createdAt().toInstant()).isEqualTo(ts);   // created_at is derived from the id
        assertThat(sale.txnRef()).startsWith("P2M").hasSize(3 + 8 + 12);
        assertThat(jdbc.sql("SELECT tableoid::regclass::text FROM transactions WHERE id = :id")
                .param("id", sale.transactionId()).query(String.class).single())
                .isEqualTo(dayPartition("transactions", ts));

        String plan = String.join("\n", jdbc.sql("EXPLAIN SELECT * FROM transactions WHERE id = '" + sale.transactionId() + "'")
                .query(String.class).list());
        assertThat(Pattern.compile("transactions_\\d{8}\\b(?!_)").matcher(plan).results().map(MatchResult::group)
                .distinct()).containsExactly(dayPartition("transactions", ts));   // exactly one partition scanned
    }

    @Test
    void refundMustBeNewerThanItsOriginal() {
        CustomerResponse buyer = customer("100.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        PaymentResponse sale = paymentService.p2m(key(), new P2mRequest(buyer.customerId(), shop.merchantCode(), amt("10")));
        paymentService.refund(key(), shop.merchantId(), new RefundRequest(sale.transactionId(), amt("4")));

        // refundedTotal() prunes with id > original id; the CHECK keeps that safe.
        UUID olderThanSale = UuidV7Generator.lowerBound(UuidV7Generator.timestamp(sale.transactionId()));
        long bucket = accountRepository.pendingBuckets(shop.merchantId(), "BDT").getFirst().id();
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transactions (id, txn_ref, txn_type, status, payer_account_id, payee_account_id,
                                                  merchant_id, amount, related_txn_id)
                        VALUES (:id, 'X', 'REFUND', 'SUCCESS', :bucket, :wallet, :m, 1, :rel)""")
                .param("id", new UUID(olderThanSale.getMostSignificantBits() | 0x7000L, 0x8000_0000_0000_0000L))
                .param("bucket", bucket).param("wallet", buyer.walletAccountId())
                .param("m", shop.merchantId()).param("rel", sale.transactionId()).update())
                .hasMessageContaining("transactions");
        assertLedgerConsistent();
    }

    @Test
    void unbalancedPostingIsRejectedAtCommit() {
        long wallet = customer("0").walletAccountId();
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(s -> jdbc.sql("""
                        INSERT INTO ledger_entries (source_type, source_id, account_id, direction, amount, balance_after)
                        VALUES ('ADJUSTMENT', :sid, :acc, 'C', 5, 5)""")
                .param("sid", uuidV7Generator.nextId()).param("acc", wallet).update()))
                .rootCause().hasMessageContaining("unbalanced posting");
    }

    @Test
    void maintenanceCreatesDailyPartitionsIdempotently() {
        int first = jdbc.sql("SELECT ensure_daily_partitions('ledger_entries', CURRENT_DATE + 30, 2)")
                .query(Integer.class).single();
        int again = jdbc.sql("SELECT ensure_daily_partitions('ledger_entries', CURRENT_DATE + 30, 2)")
                .query(Integer.class).single();
        assertThat(first).isEqualTo(2);
        assertThat(again).isZero();
    }
}
