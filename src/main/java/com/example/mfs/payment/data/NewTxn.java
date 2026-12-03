package com.example.mfs.payment.data;

import java.math.BigDecimal;
import java.util.UUID;

public record NewTxn(
        UUID id,
        String txnRef,
        String txnType,
        String status,
        long payerAccountId,
        long payeeAccountId,
        Long merchantId,
        Long agentId,
        BigDecimal amount,
        BigDecimal feeAmount,
        BigDecimal agentCommission,
        String currency,
        UUID relatedTxnId,
        String failureCode
) {
}
