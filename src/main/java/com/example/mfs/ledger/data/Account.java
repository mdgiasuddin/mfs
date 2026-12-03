package com.example.mfs.ledger.data;

import java.math.BigDecimal;

public record Account(
        long id,
        String ownerType,
        Long customerId,
        Long merchantId,
        Long agentId,
        String accountType,
        Long parentAccountId,
        Integer bucketNo,
        String currency,
        BigDecimal balance,
        boolean allowNegative,
        String status
) {

    public boolean isNotActive() {
        return !"ACTIVE".equals(status);
    }

    /**
     * Whether {@code amount} can be debited without breaching the non-negative rule.
     */
    public boolean canDebit(BigDecimal amount) {
        return allowNegative || balance.compareTo(amount) >= 0;
    }
}
