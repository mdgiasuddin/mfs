package com.example.mfs.onboarding.data;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.time.LocalDate;

public record CreateFeeRuleRequest(
        @NotNull
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        @NotNull @Min(0) @Max(10000)
        Integer mdrBps,
        @PositiveOrZero
        BigDecimal fixedFee,
        @Min(0) @Max(10000)
        Integer taxBps
) {
}
