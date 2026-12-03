package com.example.mfs.payment.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * amount: what the payee receives. fee: charge on top (cash-out only, else 0).
 * totalAmount: what the payer is debited (amount + fee).
 */
public record PaymentResponse(
        UUID transactionId,
        String txnRef,
        String txnType,
        String status,
        BigDecimal amount,
        BigDecimal fee,
        BigDecimal totalAmount,
        String currency,
        long payerAccountId,
        long payeeAccountId,
        Long merchantId,
        Long agentId,
        UUID relatedTransactionId,
        OffsetDateTime createdAt
) {
}
