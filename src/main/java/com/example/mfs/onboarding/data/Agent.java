package com.example.mfs.onboarding.data;

public record Agent(
        long id,
        String agentCode,
        String msisdn,
        String name,
        String status
) {

    public boolean isNotActive() {
        return !"ACTIVE".equals(status);
    }
}
