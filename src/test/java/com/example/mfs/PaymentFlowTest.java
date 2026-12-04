package com.example.mfs;

import com.example.mfs.common.ApiException;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import com.example.mfs.payment.data.P2mRequest;
import com.example.mfs.payment.data.P2pRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.payment.data.RefundRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentFlowTest extends IntegrationTest {

    @Test
    void p2pMovesMoneyAndReplaysOnSameKey() {
        CustomerResponse alice = customer("500.00");
        CustomerResponse bob = customer("0");
        String k = key();

        PaymentResponse first = paymentService.p2p(k, new P2pRequest(alice.customerId(), bob.msisdn(), amt("120.50")));
        PaymentResponse replay = paymentService.p2p(k, new P2pRequest(alice.customerId(), bob.msisdn(), amt("120.50")));

        assertThat(replay.transactionId()).isEqualTo(first.transactionId());
        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("379.50");
        assertThat(walletBalance(bob.customerId())).isEqualByComparingTo("120.50");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM ledger_entries WHERE source_id = :id AND source_type = 'TRANSACTION'")
                .param("id", first.transactionId()).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'P2P_COMPLETED'")
                .query(Long.class).single()).isEqualTo(1);
        assertLedgerConsistent();
    }

    @Test
    void sameKeyDifferentPayloadIsRejected() {
        CustomerResponse alice = customer("500.00");
        CustomerResponse bob = customer("0");
        String k = key();
        paymentService.p2p(k, new P2pRequest(alice.customerId(), bob.msisdn(), amt("10")));

        assertThatThrownBy(() -> paymentService.p2p(k, new P2pRequest(alice.customerId(), bob.msisdn(), amt("11"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void insufficientFundsIsRecordedAndReplayed() {
        CustomerResponse alice = customer("50.00");
        CustomerResponse bob = customer("0");
        String k = key();
        P2pRequest req = new P2pRequest(alice.customerId(), bob.msisdn(), amt("50.01"));

        assertThatThrownBy(() -> paymentService.p2p(k, req)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INSUFFICIENT_FUNDS");
        assertThatThrownBy(() -> paymentService.p2p(k, req)).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INSUFFICIENT_FUNDS");

        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("50.00");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transactions WHERE status = 'FAILED' AND failure_code = 'INSUFFICIENT_FUNDS'")
                .query(Long.class).single()).isEqualTo(1);
        assertLedgerConsistent();
    }

    @Test
    void rejectsMoreThanTwoDecimals() {
        CustomerResponse alice = customer("50.00");
        CustomerResponse bob = customer("0");
        assertThatThrownBy(() -> paymentService.p2p(key(), new P2pRequest(alice.customerId(), bob.msisdn(), amt("1.001"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("INVALID_AMOUNT");
    }

    @Test
    void concurrentPaymentsNeverOverdraw() throws Exception {
        CustomerResponse payer = customer("100.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger declined = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            futures.add(pool.submit(() -> {
                try {
                    paymentService.p2m(key(), new P2mRequest(payer.customerId(), shop.merchantCode(), amt("10.00")));
                    ok.incrementAndGet();
                } catch (ApiException e) {
                    assertThat(e.code()).isEqualTo("INSUFFICIENT_FUNDS");
                    declined.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(ok.get()).isEqualTo(10);
        assertThat(declined.get()).isEqualTo(15);
        assertThat(walletBalance(payer.customerId())).isEqualByComparingTo("0.00");
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("100.00");
        // spread across buckets rather than one hot row
        assertThat(jdbc.sql("SELECT COUNT(DISTINCT payee_account_id) FROM transactions WHERE txn_type = 'P2M' AND status = 'SUCCESS'")
                .query(Long.class).single()).isGreaterThan(1);
        assertLedgerConsistent();
    }

    @Test
    void concurrentDuplicatesExecuteOnce() throws Exception {
        CustomerResponse alice = customer("100.00");
        CustomerResponse bob = customer("0");
        String k = key();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        Set<UUID> ids = ConcurrentHashMap.newKeySet();
        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            calls.add(() -> ids.add(paymentService.p2p(k, new P2pRequest(alice.customerId(), bob.msisdn(), amt("30"))).transactionId()));
        }
        for (Future<Object> f : pool.invokeAll(calls)) {
            f.get();
        }
        pool.shutdown();

        assertThat(ids).hasSize(1);
        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("70.00");
    }

    @Test
    void refundIsCappedAtOriginalAmount() {
        CustomerResponse buyer = customer("100.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        PaymentResponse sale = paymentService.p2m(key(), new P2mRequest(buyer.customerId(), shop.merchantCode(), amt("60")));

        paymentService.refund(key(), shop.merchantId(), new RefundRequest(sale.transactionId(), amt("40")));
        assertThatThrownBy(() -> paymentService.refund(key(), shop.merchantId(), new RefundRequest(sale.transactionId(), amt("20.01"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("REFUND_EXCEEDS_ORIGINAL");
        paymentService.refund(key(), shop.merchantId(), new RefundRequest(sale.transactionId(), amt("20")));

        assertThat(walletBalance(buyer.customerId())).isEqualByComparingTo("100.00");
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        assertLedgerConsistent();
    }

    @Test
    void merchantCannotRefundAnotherMerchantsSale() {
        CustomerResponse buyer = customer("100.00");
        MerchantResponse a = merchant("T+0", 0, "0", 0, 0, "0");
        MerchantResponse b = merchant("T+0", 0, "0", 0, 0, "0");
        PaymentResponse sale = paymentService.p2m(key(), new P2mRequest(buyer.customerId(), a.merchantCode(), amt("60")));

        assertThatThrownBy(() -> paymentService.refund(key(), b.merchantId(), new RefundRequest(sale.transactionId(), amt("1"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("NOT_REFUNDABLE");
    }

    @Test
    void ledgerAndTransactionsAreImmutable() {
        CustomerResponse alice = customer("10.00");
        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_entries SET amount = 1").update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("UPDATE transactions SET amount = 1").update())
                .hasMessageContaining("immutable column");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM transactions").update())
                .hasMessageContaining("cannot be deleted");
        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("10.00");
    }
}
