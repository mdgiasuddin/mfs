package com.example.mfs.payout.data;

import java.math.BigDecimal;
import java.util.UUID;

public record Claimed(
        UUID id,
        long merchantId,
        BigDecimal amount,
        String bankCode,
        String accountNo,
        boolean resubmit,
        int attempts
) {
}
