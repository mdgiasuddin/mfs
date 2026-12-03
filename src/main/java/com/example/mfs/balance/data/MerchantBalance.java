package com.example.mfs.balance.data;

import java.math.BigDecimal;

/**
 * pending: sum of the pending buckets (unsettled sales minus refunds; can be negative).
 * available: settled, awaiting payout. reserve: rolling hold. total = pending + available + reserve.
 */
public record MerchantBalance(
        long merchantId,
        String merchantCode,
        String currency,
        BigDecimal pending,
        BigDecimal available,
        BigDecimal reserve,
        BigDecimal total
) {
}
