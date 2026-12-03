package com.example.mfs.onboarding.data;

public record AgentResponse(
        long agentId,
        String agentCode,
        long walletAccountId,
        long feePendingAccountId
) {
}
