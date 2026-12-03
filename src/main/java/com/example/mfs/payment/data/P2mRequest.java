package com.example.mfs.payment.data;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public record P2mRequest(
        @NotNull
        Long payerCustomerId,
        @NotBlank
        String merchantCode,
        @NotNull @Positive @Digits(integer = 18, fraction = 2)
        BigDecimal amount
) {
}
