package com.example.mfs.payment.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record PaymentResponse(
        UUID transactionId,
        String txnRef,
        String txnType,
        String status,
        BigDecimal amount,
        String currency,
        long payerAccountId,
        long payeeAccountId,
        Long merchantId,
        UUID relatedTransactionId,
        OffsetDateTime createdAt
) {
}
