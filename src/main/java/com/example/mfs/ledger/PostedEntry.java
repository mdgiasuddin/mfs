package com.example.mfs.ledger;

import java.math.BigDecimal;

public record PostedEntry(long id, long accountId, char direction, BigDecimal amount, BigDecimal balanceAfter,
                          long ledgerSeq) {
}
