package com.example.mfs.settlement.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * One settlement run per date. cutoffAt is fixed when the run is created and reused by every rerun.
 */
public record SettlementRun(
        long id,
        LocalDate settlementDate,
        OffsetDateTime cutoffAt,
        String status,
        int merchantsTotal,
        int merchantsDone,
        int merchantsFailed,
        BigDecimal grossTotal,
        BigDecimal netTotal,
        int agentsDone,
        int agentsFailed,
        BigDecimal agentChargeTotal,
        OffsetDateTime startedAt,
        OffsetDateTime completedAt
) {
}
