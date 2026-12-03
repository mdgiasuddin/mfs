package com.example.mfs.onboarding.data;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Cash-out charge = amount * feeBps / 10000 + fixedFee; agentShareBps of the charge is the
 * agent's commission, the rest is system revenue.
 */
public record CreateCashOutFeeRuleRequest(
        @NotNull
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        @NotNull @Min(0) @Max(10000)
        Integer feeBps,
        @PositiveOrZero
        BigDecimal fixedFee,
        @NotNull @Min(0) @Max(10000)
        Integer agentShareBps
) {
}
