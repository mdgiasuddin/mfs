package com.example.mfs.onboarding.data;

public record CustomerResponse(
        long customerId,
        String msisdn,
        long walletAccountId
) {
}
