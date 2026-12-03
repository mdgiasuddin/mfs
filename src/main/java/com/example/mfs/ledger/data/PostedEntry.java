package com.example.mfs.ledger.data;

import java.math.BigDecimal;

public record PostedEntry(
        long id,
        long accountId,
        char direction,
        BigDecimal amount,
        BigDecimal balanceAfter,
        long ledgerSeq
) {
}
