package com.example.mfs.settlement.data;

import java.math.BigDecimal;

public record AgentTotal(
        boolean due,
        long rows,
        BigDecimal amount,
        BigDecimal charge,
        BigDecimal commission
) {
}
