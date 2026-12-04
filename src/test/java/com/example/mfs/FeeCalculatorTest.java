package com.example.mfs;

import com.example.mfs.settlement.FeeCalculator;
import com.example.mfs.settlement.data.FeeRule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;

class FeeCalculatorTest {

    @Test
    void computesFeeTaxReserveNet() {
        var b = FeeCalculator.compute(new BigDecimal("1750.00"), 3, new BigDecimal("100.00"),
                new FeeRule(1, 150, new BigDecimal("2.00"), 1500), 1000);
        assertThat(b.fee()).isEqualByComparingTo("32.25");
        assertThat(b.tax()).isEqualByComparingTo("4.84");
        assertThat(b.reserve()).isEqualByComparingTo("161.29");
        assertThat(b.net()).isEqualByComparingTo("1451.62");
        assertThat(b.gross().subtract(b.refund()))
                .isEqualByComparingTo(b.net().add(b.fee()).add(b.tax()).add(b.reserve()));
    }

    @Test
    void negativeNetHasNoReserve() {
        var b = FeeCalculator.compute(new BigDecimal("10.00"), 1, new BigDecimal("30.00"),
                new FeeRule(1, 100, ZERO, 0), 1000);
        assertThat(b.reserve()).isEqualByComparingTo("0");
        assertThat(b.net()).isEqualByComparingTo("-20.10");
        assertThat(b.negative()).isTrue();
    }

    @Test
    void halfUpRounding() {
        // 0.333... -> 0.33 ; 0.335 -> 0.34
        var b = FeeCalculator.compute(new BigDecimal("33.50"), 1, ZERO,
                new FeeRule(1, 100, ZERO, 0), 0);
        assertThat(b.fee()).isEqualByComparingTo("0.34");
    }
}
