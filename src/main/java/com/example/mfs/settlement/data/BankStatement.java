package com.example.mfs.settlement.data;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;

public record BankStatement(
        @NotNull @PositiveOrZero
        BigDecimal total,
        String fileRef
) {
}
