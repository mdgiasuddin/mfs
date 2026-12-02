package com.example.mfs.onboarding;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.time.LocalDate;

public final class OnboardingDtos {

    private OnboardingDtos() {
    }

    public record CreateCustomerRequest(
            @NotBlank @Pattern(regexp = "\\+?[0-9]{8,15}") String msisdn,
            @NotBlank String fullName,
            @Min(1) @Max(3) Integer kycLevel) {
    }

    public record CustomerResponse(long customerId, String msisdn, long walletAccountId) {
    }

    public record CreateMerchantRequest(
            @NotBlank String merchantCode,
            @NotBlank String legalName,
            @Pattern(regexp = "T\\+[012]") String settlementCycle,
            String payoutBankCode,
            String payoutAccountNo,
            @PositiveOrZero BigDecimal minPayoutAmount,
            @Min(0) @Max(10000) Integer reserveBps,
            @Min(1) @Max(256) Integer pendingBuckets) {
    }

    public record MerchantResponse(long merchantId, String merchantCode, long pendingHeaderAccountId,
                                   int pendingBuckets, long availableAccountId, long reserveAccountId) {
    }

    public record CreateFeeRuleRequest(
            @NotNull LocalDate effectiveFrom,
            LocalDate effectiveTo,
            @NotNull @Min(0) @Max(10000) Integer mdrBps,
            @PositiveOrZero BigDecimal fixedFee,
            @Min(0) @Max(10000) Integer taxBps) {
    }

    public record FeeRuleResponse(long feeRuleId) {
    }
}
