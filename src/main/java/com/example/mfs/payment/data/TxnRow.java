package com.example.mfs.payment.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record TxnRow(
        UUID id,
        String txnRef,
        String txnType,
        String status,
        long payerAccountId,
        long payeeAccountId,
        Long merchantId,
        BigDecimal amount,
        String currency,
        OffsetDateTime createdAt
) {
}
