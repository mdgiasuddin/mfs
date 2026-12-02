package com.example.mfs.payment;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {
    }

    /**
     * payerCustomerId would come from the authenticated principal in production.
     */
    public record P2pRequest(@NotNull Long payerCustomerId, @NotBlank String payeeMsisdn,
                             @NotNull @Positive @Digits(integer = 18, fraction = 2) BigDecimal amount) {
    }

    public record P2mRequest(@NotNull Long payerCustomerId, @NotBlank String merchantCode,
                             @NotNull @Positive @Digits(integer = 18, fraction = 2) BigDecimal amount) {
    }

    public record RefundRequest(@NotNull UUID originalTransactionId,
                                @NotNull @Positive @Digits(integer = 18, fraction = 2) BigDecimal amount) {
    }

    public record CashInRequest(@NotNull Long customerId,
                                @NotNull @Positive @Digits(integer = 18, fraction = 2) BigDecimal amount) {
    }

    public record PaymentResponse(UUID transactionId, String txnRef, String txnType, String status,
                                  BigDecimal amount, String currency, long payerAccountId, long payeeAccountId,
                                  Long merchantId, UUID relatedTransactionId, OffsetDateTime createdAt) {
    }

    public record ErrorBody(String code, String message, UUID transactionId) {
    }
}
