package com.example.mfs.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class Money {

    public static final int SCALE = 2;

    private Money() {
    }

    /**
     * Validates a client-supplied amount: positive, at most 2 decimals. Returns it at scale 2.
     */
    public static BigDecimal requirePositive(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.unprocessable("INVALID_AMOUNT", "Amount must be greater than zero");
        }
        if (amount.stripTrailingZeros().scale() > SCALE) {
            throw ApiException.unprocessable("INVALID_AMOUNT", "Amount may have at most 2 decimal places");
        }
        return amount.setScale(SCALE, RoundingMode.UNNECESSARY);
    }

    /**
     * amount * bps / 10_000, rounded half-up to 2 decimals.
     */
    public static BigDecimal bps(BigDecimal amount, int bps) {
        return amount.multiply(BigDecimal.valueOf(bps))
                .divide(BigDecimal.valueOf(10_000), SCALE, RoundingMode.HALF_UP);
    }

    public static BigDecimal zero() {
        return BigDecimal.ZERO.setScale(SCALE);
    }
}
