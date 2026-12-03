package com.example.mfs.onboarding.data;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record CreateAgentRequest(
        @NotBlank
        String agentCode,
        @NotBlank @Pattern(regexp = "\\+?[0-9]{8,15}")
        String msisdn,
        @NotBlank
        String name
) {
}
