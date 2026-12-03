package com.example.mfs.ledger.data;

import java.math.BigDecimal;

public record BalanceRow(
        BigDecimal balance,
        String currency
) {
}
