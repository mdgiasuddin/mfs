package com.example.mfs.payment.data;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

/**
 * Admin: issues e-money from FLOAT into an agent's wallet (the agent bought float).
 */
public record FloatInRequest(
        @NotNull
        Long agentId,
        @NotNull @Positive @Digits(integer = 18, fraction = 2)
        BigDecimal amount
) {
}
