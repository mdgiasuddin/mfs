package com.example.mfs.balance.data;

import java.math.BigDecimal;

/**
 * balance: the agent's e-money float (AGENT_WALLET), spendable on cash-ins.
 * unsettledCharges: cash-out charges in AGENT_FEE_PENDING, not yet distributed.
 * pendingCommission: the agent's share of those charges, credited to the wallet by the next
 * agent settlement.
 */
public record AgentBalance(
        long agentId,
        String agentCode,
        long walletAccountId,
        String currency,
        BigDecimal balance,
        String accountStatus,
        BigDecimal unsettledCharges,
        BigDecimal pendingCommission
) {
}
