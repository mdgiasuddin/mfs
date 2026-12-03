package com.example.mfs.payment.data;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

/**
 * Agent cash-in: the agent takes cash and moves e-money from its wallet to the customer's.
 * The agent comes from the path (the authenticated agent in production).
 */
public record CashInRequest(
        @NotBlank
        String customerMsisdn,
        @NotNull @Positive @Digits(integer = 18, fraction = 2)
        BigDecimal amount
) {
}
