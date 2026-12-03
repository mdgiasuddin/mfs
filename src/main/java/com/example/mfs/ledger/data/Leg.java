package com.example.mfs.ledger.data;

import java.math.BigDecimal;

/**
 * One side of a double-entry posting.
 */
public record Leg(long accountId, char direction, BigDecimal amount) {

    public static Leg debit(long accountId, BigDecimal amount) {
        return new Leg(accountId, 'D', amount);
    }

    public static Leg credit(long accountId, BigDecimal amount) {
        return new Leg(accountId, 'C', amount);
    }

    public BigDecimal signedDelta() {
        return direction == 'C' ? amount : amount.negate();
    }
}
