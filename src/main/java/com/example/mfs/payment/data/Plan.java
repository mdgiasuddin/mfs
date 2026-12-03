package com.example.mfs.payment.data;

import java.util.UUID;

/**
 * What a flow resolved: who pays whom, and how the row is classified.
 */
public record Plan(
        String txnType,
        long payerAccountId,
        long payeeAccountId,
        Long merchantId,
        UUID relatedTxnId,
        String eventType
) {
}
