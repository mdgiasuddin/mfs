package com.example.mfs.onboarding.data;

import org.springframework.util.StringUtils;

import java.math.BigDecimal;

public record Merchant(
        long id,
        String merchantCode,
        String legalName,
        String status,
        String settlementCycle,
        String payoutBankCode,
        String payoutAccountNo,
        BigDecimal minPayoutAmount,
        int reserveBps,
        int pendingBuckets
) {

    public boolean isNotActive() {
        return !"ACTIVE".equals(status);
    }

    public boolean hasPayoutDetails() {
        return StringUtils.hasText(payoutBankCode) && StringUtils.hasText(payoutAccountNo);
    }

    /**
     * n in T+n.
     */
    public int cycleDays() {
        return Integer.parseInt(settlementCycle.substring(2));
    }
}
