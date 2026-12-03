package com.example.mfs.balance.data;

import java.math.BigDecimal;

public record CustomerBalance(
        long customerId,
        String msisdn,
        long walletAccountId,
        String currency,
        BigDecimal balance,
        String accountStatus
) {
}
