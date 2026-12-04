package com.example.mfs.payout;

import com.example.mfs.payout.data.BankResult;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Bank transfer API. Implementations must be idempotent on {@code payoutId}: submitting
 * the same id twice must not move money twice (the id is sent as the bank-side reference).
 */
public interface BankGateway {

    BankResult submit(UUID payoutId, String bankCode, String accountNo, BigDecimal amount);

    /**
     * For payouts stuck in SENT (crash or timeout after submit).
     */
    BankResult status(UUID payoutId);
}
