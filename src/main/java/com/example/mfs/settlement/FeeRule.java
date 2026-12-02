package com.example.mfs.settlement;

import java.math.BigDecimal;

public record FeeRule(long id, int mdrBps, BigDecimal fixedFee, int taxBps) {
}
