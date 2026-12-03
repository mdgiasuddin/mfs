package com.example.mfs.onboarding.data;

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
        return payoutBankCode != null && !payoutBankCode.isBlank()
                && payoutAccountNo != null && !payoutAccountNo.isBlank();
    }

    /**
     * n in T+n.
     */
    public int cycleDays() {
        return Integer.parseInt(settlementCycle.substring(2));
    }
}
