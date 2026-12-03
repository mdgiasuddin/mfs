package com.example.mfs.settlement.data;

import java.math.BigDecimal;

public record FeeRule(
        long id,
        int mdrBps,
        BigDecimal fixedFee,
        int taxBps
) {
}
