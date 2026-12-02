package com.example.mfs;

import com.example.mfs.onboarding.OnboardingDtos.CustomerResponse;
import com.example.mfs.onboarding.OnboardingDtos.MerchantResponse;
import com.example.mfs.payment.PaymentDtos.P2mRequest;
import com.example.mfs.payment.PaymentDtos.PaymentResponse;
import com.example.mfs.payment.PaymentDtos.RefundRequest;
import com.example.mfs.settlement.SettlementService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import static org.assertj.core.api.Assertions.assertThat;

@AutoConfigureMockMvc
class BalanceQueryTest extends IntegrationTest {

    @Autowired
    MockMvcTester mvc;
    @Autowired
    SettlementService settlement;

    @Test
    void customerBalanceReflectsPayments() {
        CustomerResponse alice = customer("500.00");
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 0, "0");
        payments.p2m(key(), new P2mRequest(alice.customerId(), shop.merchantCode(), amt("120.25")));

        assertThat(mvc.get().uri("/api/v1/customers/{id}/balance", alice.customerId())).hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.customerId", v -> v.assertThat().isEqualTo((int) alice.customerId()))
                .hasPathSatisfying("$.msisdn", v -> v.assertThat().isEqualTo(alice.msisdn()))
                .hasPathSatisfying("$.walletAccountId", v -> v.assertThat().isEqualTo((int) alice.walletAccountId()))
                .hasPathSatisfying("$.currency", v -> v.assertThat().isEqualTo("BDT"))
                .hasPathSatisfying("$.balance", v -> v.assertThat().isEqualTo(379.75))
                .hasPathSatisfying("$.accountStatus", v -> v.assertThat().isEqualTo("ACTIVE"));
    }

    @Test
    void merchantBalanceSplitsPendingAvailableAndReserve() {
        CustomerResponse buyer = customer("10000.00");
        // no fees, 10% reserve, payout minimum high enough that available is not swept
        MerchantResponse shop = merchant("T+0", 0, "0", 0, 1000, "100000");
        PaymentResponse sale = payments.p2m(key(), new P2mRequest(buyer.customerId(), shop.merchantCode(), amt("1000.00")));
        payments.refund(key(), shop.merchantId(), new RefundRequest(sale.transactionId(), amt("100.00")));

        assertThat(mvc.get().uri("/api/v1/merchants/{id}/balance", shop.merchantId())).hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.merchantCode", v -> v.assertThat().isEqualTo(shop.merchantCode()))
                .hasPathSatisfying("$.pending", v -> v.assertThat().isEqualTo(900.0))
                .hasPathSatisfying("$.available", v -> v.assertThat().isEqualTo(0.0))
                .hasPathSatisfying("$.reserve", v -> v.assertThat().isEqualTo(0.0))
                .hasPathSatisfying("$.total", v -> v.assertThat().isEqualTo(900.0));

        settlement.run(today());

        assertThat(mvc.get().uri("/api/v1/merchants/{id}/balance", shop.merchantId())).hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.pending", v -> v.assertThat().isEqualTo(0.0))
                .hasPathSatisfying("$.available", v -> v.assertThat().isEqualTo(810.0))
                .hasPathSatisfying("$.reserve", v -> v.assertThat().isEqualTo(90.0))
                .hasPathSatisfying("$.total", v -> v.assertThat().isEqualTo(900.0));
        assertLedgerConsistent();
    }

    @Test
    void unknownOwnersAre404() {
        assertThat(mvc.get().uri("/api/v1/customers/999999/balance")).hasStatus(HttpStatus.NOT_FOUND)
                .bodyJson().hasPathSatisfying("$.code", v -> v.assertThat().isEqualTo("CUSTOMER_NOT_FOUND"));
        assertThat(mvc.get().uri("/api/v1/merchants/999999/balance")).hasStatus(HttpStatus.NOT_FOUND)
                .bodyJson().hasPathSatisfying("$.code", v -> v.assertThat().isEqualTo("MERCHANT_NOT_FOUND"));
    }
}
