package com.example.mfs.settlement.data;

import java.math.BigDecimal;

public record Breakdown(
        BigDecimal gross,
        BigDecimal refund,
        BigDecimal fee,
        BigDecimal tax,
        BigDecimal reserve,
        BigDecimal net
) {
    public boolean negative() {
        return net.signum() < 0;
    }
}
