package com.example.mfs.settlement.data;

import java.math.BigDecimal;
import java.util.List;

import static java.math.BigDecimal.ZERO;

/**
 * Totals over the due buckets.
 */
public record MerchantTotal(
        BigDecimal gross,
        int sales,
        BigDecimal refund,
        int rows
) {
    public MerchantTotal(List<MerchantBucketTotal> buckets) {
        BigDecimal gross = ZERO;
        BigDecimal refund = ZERO;
        long sales = 0;
        long rows = 0;
        for (MerchantBucketTotal b : buckets) {
            gross = gross.add(b.sales());
            refund = refund.add(b.refunds());
            sales += b.saleCount();
            rows += b.rows();
        }

        this(gross, Math.toIntExact(sales), refund, Math.toIntExact(rows));
    }
}
