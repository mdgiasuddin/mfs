package com.example.mfs.payment.data;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

/**
 * Customer cash-out at an agent. amount is what the agent pays out in cash; the customer is
 * debited amount + the cash-out charge. payerCustomerId would come from the authenticated principal.
 */
public record CashOutRequest(
        @NotNull
        Long payerCustomerId,
        @NotBlank
        String agentCode,
        @NotNull @Positive @Digits(integer = 18, fraction = 2)
        BigDecimal amount
) {
}
