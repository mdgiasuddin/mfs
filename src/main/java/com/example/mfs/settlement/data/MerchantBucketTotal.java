package com.example.mfs.settlement.data;

import java.math.BigDecimal;

/**
 * Per pending bucket and side of to_seq: what the merchant's rows after from_seq hold.
 */
public record MerchantBucketTotal(
        long bucket,
        boolean due,
        BigDecimal sales,
        long saleCount,
        BigDecimal refunds,
        long rows,
        long unexpected
) {
    public BigDecimal net() {
        return sales.subtract(refunds);
    }
}
