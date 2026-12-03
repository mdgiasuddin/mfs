package com.example.mfs.settlement.data;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Result of one agent settlement. Amounts are null unless POSTED.
 */
public record AgentOutcome(
        Result result,
        UUID settlementId,
        BigDecimal charge,
        BigDecimal agentCommission,
        BigDecimal systemAmount
) {
    public static AgentOutcome of(Result result) {
        return new AgentOutcome(result, null, null, null, null);
    }
}
