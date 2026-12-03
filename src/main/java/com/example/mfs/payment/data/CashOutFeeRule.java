package com.example.mfs.payment.data;

import java.math.BigDecimal;

public record CashOutFeeRule(
        long id,
        int feeBps,
        BigDecimal fixedFee,
        int agentShareBps
) {
}
