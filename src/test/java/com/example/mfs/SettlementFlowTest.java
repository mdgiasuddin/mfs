package com.example.mfs;

import com.example.mfs.onboarding.data.CreateFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateMerchantRequest;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import com.example.mfs.payment.data.P2mRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.payment.data.RefundRequest;
import com.example.mfs.payout.PayoutService;
import com.example.mfs.payout.data.ProcessSummary;
import com.example.mfs.settlement.SettlementService;
import com.example.mfs.settlement.data.CheckResult;
import com.example.mfs.settlement.data.RunSummary;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.example.mfs.ledger.data.AccountType.BANK_PAYOUT_CLEARING;
import static com.example.mfs.ledger.data.AccountType.FEE_REVENUE;
import static com.example.mfs.ledger.data.AccountType.TAX_PAYABLE;
import static com.example.mfs.payout.data.Status.CONFIRMED;
import static com.example.mfs.payout.data.Status.PENDING;
import static com.example.mfs.payout.data.Status.REJECTED;
import static com.example.mfs.settlement.data.Result.HELD;
import static com.example.mfs.settlement.data.Result.NOTHING_TO_SETTLE;
import static com.example.mfs.settlement.data.Result.POSTED;
import static org.assertj.core.api.Assertions.assertThat;

class SettlementFlowTest extends IntegrationTest {

    @Autowired
    SettlementService settlementService;
    @Autowired
    PayoutService payoutService;

    private PaymentResponse sale(CustomerResponse c, MerchantResponse m, String amount) {
        return paymentService.p2m(key(), new P2mRequest(c.customerId(), m.merchantCode(), amt(amount)));
    }

    private Map<String, Object> settlementRow(long merchantId) {
        return jdbc.sql("SELECT * FROM merchant_settlements WHERE merchant_id = :m ORDER BY id DESC LIMIT 1")
                .param("m", merchantId).query().singleRow();
    }

    @Test
    void settlesNetOfRefundsFeesTaxReserveAndPaysOut() {
        CustomerResponse buyer = customer("10000.00");
        // 1.50% MDR + 2.00 per sale, 15% tax on fee, 10% reserve
        MerchantResponse shop = merchant("T+0", 150, "2.00", 1500, 1000, "0");
        PaymentResponse s1 = sale(buyer, shop, "1000.00");
        sale(buyer, shop, "500.00");
        sale(buyer, shop, "250.00");
        paymentService.refund(key(), shop.merchantId(), new RefundRequest(s1.transactionId(), amt("100.00")));

        RunSummary summary = settlementService.run(today());

        // gross 1750, refund 100; fee = 26.25 + 6.00 = 32.25; tax = 4.84 (4.8375);
        // before reserve = 1612.91; reserve = 161.29; net = 1451.62
        assertThat(summary.outcomes()).containsEntry(POSTED, 1);
        assertThat(summary.run().status()).isEqualTo("COMPLETED");
        Map<String, Object> ms = settlementRow(shop.merchantId());
        assertThat((BigDecimal) ms.get("gross_amount")).isEqualByComparingTo("1750.00");
        assertThat((BigDecimal) ms.get("refund_amount")).isEqualByComparingTo("100.00");
        assertThat((BigDecimal) ms.get("fee_amount")).isEqualByComparingTo("32.25");
        assertThat((BigDecimal) ms.get("tax_amount")).isEqualByComparingTo("4.84");
        assertThat((BigDecimal) ms.get("reserve_amount")).isEqualByComparingTo("161.29");
        assertThat((BigDecimal) ms.get("net_amount")).isEqualByComparingTo("1451.62");
        assertThat(ms.get("txn_count")).isEqualTo(4);
        assertThat(ms.get("status")).isEqualTo("PAYOUT_PENDING");

        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        assertThat(balance(shop.availableAccountId())).isEqualByComparingTo("0");   // swept into payout
        assertThat(balance(shop.reserveAccountId())).isEqualByComparingTo("161.29");
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("32.25");
        assertThat(systemBalance(TAX_PAYABLE)).isEqualByComparingTo("4.84");
        assertThat(systemBalance(BANK_PAYOUT_CLEARING)).isEqualByComparingTo("1451.62");
        assertThat(summary.checks()).hasSize(9).allMatch(CheckResult::passed);

        // payout worker: bank confirms -> PAID
        ProcessSummary ps = payoutService.processDue();
        assertThat(ps.confirmed()).isEqualTo(1);
        assertThat(settlementRow(shop.merchantId()).get("status")).isEqualTo("PAID");

        // bank statement reconciliation
        assertThat(settlementBankCheck("1451.62")).isTrue();
        assertThat(settlementBankCheck("1451.00")).isFalse();

        // rerun is a no-op
        RunSummary again = settlementService.run(today());
        assertThat(again.outcomes()).isEmpty();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM merchant_settlements").query(Long.class).single()).isEqualTo(1);
        assertLedgerConsistent();
    }

    @Autowired
    com.example.mfs.settlement.ReconciliationService reconciliation;

    private boolean settlementBankCheck(String total) {
        return reconciliation.reconcileBankStatement(today(), amt(total), "stmt.csv").passed();
    }

    @Test
    void tPlusOneExcludesTodaysSalesUntilTomorrowsRun() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+1", 0, "0", 0, 0, "0");
        sale(buyer, shop, "100.00");

        RunSummary todayRun = settlementService.run(today());
        assertThat(todayRun.outcomes()).containsEntry(NOTHING_TO_SETTLE, 1);
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("100.00");

        RunSummary tomorrow = settlementService.run(today().plusDays(1));
        assertThat(tomorrow.outcomes()).containsEntry(POSTED, 1);
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        assertLedgerConsistent();
    }

    @Test
    void lateSalesAfterWatermarkWaitForTheNextRun() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        sale(buyer, shop, "100.00");
        settlementService.run(today());
        sale(buyer, shop, "40.00");   // after today's watermark

        RunSummary rerun = settlementService.run(today());
        assertThat(rerun.outcomes()).isEmpty();   // run already COMPLETED
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("40.00");

        settlementService.run(today().plusDays(1));
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        assertThat(unsettledRows(shop.merchantId())).isZero();
        assertLedgerConsistent();
    }

    @Test
    void refundAfterSettlementHoldsThenNetsAgainstNextSales() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        PaymentResponse s1 = sale(buyer, shop, "100.00");
        settlementService.run(today());
        payoutService.processDue();

        paymentService.refund(key(), shop.merchantId(), new RefundRequest(s1.transactionId(), amt("30.00")));
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("-30.00");

        RunSummary day2 = settlementService.run(today().plusDays(1));
        assertThat(day2.outcomes()).containsEntry(HELD, 1);
        assertThat(settlementRow(shop.merchantId()).get("status")).isEqualTo("HELD");
        assertThat(unsettledRows(shop.merchantId())).isEqualTo(1);   // the refund is still to be netted
        assertThat(day2.checks()).allMatch(CheckResult::passed);

        sale(buyer, shop, "50.00");
        RunSummary day3 = settlementService.run(today().plusDays(2));
        assertThat(day3.outcomes()).containsEntry(POSTED, 1);
        Map<String, Object> ms = settlementRow(shop.merchantId());
        assertThat((BigDecimal) ms.get("gross_amount")).isEqualByComparingTo("50.00");
        assertThat((BigDecimal) ms.get("refund_amount")).isEqualByComparingTo("30.00");
        assertThat((BigDecimal) ms.get("net_amount")).isEqualByComparingTo("20.00");
        assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        assertThat(day3.checks()).allMatch(CheckResult::passed);
        assertLedgerConsistent();
    }

    @Test
    void belowMinimumPayoutCarriesOverAndIsSweptLater() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "100.00");
        sale(buyer, shop, "60.00");
        settlementService.run(today());
        assertThat(balance(shop.availableAccountId())).isEqualByComparingTo("60.00");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM payouts").query(Long.class).single()).isZero();

        sale(buyer, shop, "50.00");
        settlementService.run(today().plusDays(1));
        assertThat(balance(shop.availableAccountId())).isEqualByComparingTo("0");
        assertThat(jdbc.sql("SELECT amount FROM payouts").query(BigDecimal.class).single()).isEqualByComparingTo("110.00");
        // both days' settlements are covered by the one payout
        assertThat(jdbc.sql("SELECT COUNT(*) FROM merchant_settlements WHERE status = 'PAYOUT_PENDING'")
                .query(Long.class).single()).isEqualTo(2);
        payoutService.processDue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM merchant_settlements WHERE status = 'PAID'")
                .query(Long.class).single()).isEqualTo(2);
        assertLedgerConsistent();
    }

    @Test
    void rejectedPayoutIsRetriedThenCancelledAndFundsReturned() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        sale(buyer, shop, "75.00");
        settlementService.run(today());
        bankGateway.setMode(REJECTED);

        assertThat(payoutService.processDue().failed()).isEqualTo(1);      // attempt 1 -> FAILED
        assertThat(payoutService.processDue().cancelled()).isEqualTo(1);   // attempt 2 = max -> CANCELLED

        assertThat(jdbc.sql("SELECT status FROM payouts").query(String.class).single()).isEqualTo("CANCELLED");
        assertThat(balance(shop.availableAccountId())).isEqualByComparingTo("75.00");
        assertThat(systemBalance(BANK_PAYOUT_CLEARING)).isEqualByComparingTo("0");
        assertThat(settlementRow(shop.merchantId()).get("status")).isEqualTo("POSTED");
        assertLedgerConsistent();
    }

    @Test
    void pendingBankResultIsPolledUntilConfirmed() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        sale(buyer, shop, "75.00");
        settlementService.run(today());
        bankGateway.setMode(PENDING);
        assertThat(payoutService.processDue().pending()).isEqualTo(1);

        bankGateway.setMode(CONFIRMED);
        jdbc.sql("UPDATE payouts SET next_attempt_at = now()").update();   // skip the poll delay
        assertThat(payoutService.processDue().confirmed()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT attempt_count FROM payouts").query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void merchantWithoutFeeRuleFailsAloneAndRunIsPartial() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse good = merchant("T+0", 0, "0", 0, 0, "0");
        MerchantResponse noRule = onboardingService.createMerchant(new CreateMerchantRequest(
                "NORULE", "No Rule Ltd", "T+0", "B", "A", amt("0"), 0, 2));
        sale(buyer, good, "10.00");
        sale(buyer, noRule, "20.00");

        RunSummary run = settlementService.run(today());
        assertThat(run.run().status()).isEqualTo("PARTIAL");
        assertThat(run.failures()).hasSize(1);
        assertThat(pendingTotal(noRule.merchantId())).isEqualByComparingTo("20.00");

        // fix the data and rerun the same date: only the failed merchant is processed
        onboardingService.addFeeRule(noRule.merchantId(), new CreateFeeRuleRequest(
                java.time.LocalDate.of(2020, 1, 1), null, 0, amt("0"), 0));
        RunSummary rerun = settlementService.run(today());
        assertThat(rerun.run().status()).isEqualTo("COMPLETED");
        assertThat(rerun.outcomes()).containsEntry(POSTED, 1);
        assertThat(rerun.run().merchantsDone()).isEqualTo(2);
        assertLedgerConsistent();
    }

    @Test
    void manyMerchantsSettleInParallelAcrossFeeBuckets() {
        CustomerResponse buyer = customer("100000.00");
        List<MerchantResponse> shops = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            MerchantResponse shop = merchant("T+0", 100, "1.00", 1000, 0, "0");   // 1% + 1.00, 10% tax
            shops.add(shop);
            sale(buyer, shop, "200.00");
            sale(buyer, shop, "100.00");
        }

        RunSummary run = settlementService.run(today());

        assertThat(run.outcomes()).containsEntry(POSTED, 20);
        assertThat(run.failures()).isEmpty();
        assertThat(run.checks()).allMatch(CheckResult::passed);
        // per merchant: fee = 3.00 + 2.00 = 5.00, tax = 0.50
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("100.00");
        assertThat(systemBalance(TAX_PAYABLE)).isEqualByComparingTo("10.00");
        assertThat(jdbc.sql("""
                SELECT COUNT(DISTINCT l.account_id) FROM ledger_entries l JOIN accounts a ON a.id = l.account_id
                 WHERE a.account_type = 'FEE_REVENUE' AND a.bucket_no IS NOT NULL""").query(Long.class).single())
                .isGreaterThan(1);
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM ledger_entries l JOIN accounts a ON a.id = l.account_id
                         WHERE a.owner_type = 'SYSTEM' AND a.bucket_no IS NULL AND a.account_type <> 'FLOAT'""")
                .query(Long.class).single()).isZero();   // bucketed headers are never posted to
        for (MerchantResponse shop : shops) {
            assertThat(pendingTotal(shop.merchantId())).isEqualByComparingTo("0");
        }
        assertLedgerConsistent();
    }

    @Test
    void balanceCheckIsIncrementalAndStillCatchesDrift() {
        CustomerResponse buyer = customer("1000.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 1000, "1000000");   // 10% reserve, never paid out
        sale(buyer, shop, "100.00");
        assertThat(settlementService.run(today()).checks()).allMatch(CheckResult::passed);

        // every account of the merchant got a checkpoint at its current balance
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM ledger_checkpoints c JOIN accounts a ON a.id = c.account_id
                         WHERE a.merchant_id = :m AND c.balance = a.balance""")
                .param("m", shop.merchantId()).query(Long.class).single())
                .isEqualTo(jdbc.sql("SELECT COUNT(*) FROM accounts WHERE merchant_id = :m")
                        .param("m", shop.merchantId()).query(Long.class).single());

        // a balance changed outside the ledger is caught on the next run
        jdbc.sql("UPDATE accounts SET balance = balance + 1 WHERE id = :id").param("id", shop.reserveAccountId()).update();
        sale(buyer, shop, "50.00");
        RunSummary day2 = settlementService.run(today().plusDays(1));

        CheckResult drift = day2.checks().stream().filter(c -> c.checkName().equals("ACCOUNT_BALANCE_EQ_LEDGER"))
                .findFirst().orElseThrow();
        assertThat(drift.passed()).isFalse();
        assertThat(drift.actual()).isEqualByComparingTo("1");
        assertThat(day2.run().status()).isEqualTo("FAILED");
    }
}
