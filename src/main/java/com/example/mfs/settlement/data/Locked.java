package com.example.mfs.settlement.data;

import java.math.BigDecimal;

public record Locked(
        long id,
        String type,
        BigDecimal balance
) {
}
