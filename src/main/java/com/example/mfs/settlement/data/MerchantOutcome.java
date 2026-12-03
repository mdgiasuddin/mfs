package com.example.mfs.settlement.data;

import java.util.UUID;

public record MerchantOutcome(
        Result result,
        UUID settlementId,
        Breakdown breakdown,
        UUID payoutId
) {
}
