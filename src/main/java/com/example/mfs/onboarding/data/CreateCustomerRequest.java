package com.example.mfs.onboarding.data;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record CreateCustomerRequest(
        @NotBlank @Pattern(regexp = "\\+?[0-9]{8,15}")
        String msisdn,
        @NotBlank String fullName,
        @Min(1) @Max(3) Integer kycLevel) {
}
