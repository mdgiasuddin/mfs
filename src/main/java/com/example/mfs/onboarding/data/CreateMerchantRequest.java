package com.example.mfs.onboarding.data;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;

public record CreateMerchantRequest(
        @NotBlank
        String merchantCode,
        @NotBlank
        String legalName,
        @Pattern(regexp = "T\\+[012]")
        String settlementCycle,
        String payoutBankCode,
        String payoutAccountNo,
        @PositiveOrZero
        BigDecimal minPayoutAmount,
        @Min(0) @Max(10000)
        Integer reserveBps,
        @Min(1) @Max(256)
        Integer pendingBuckets
) {
}
