package com.example.mfs.settlement.data;

import java.util.List;
import java.util.Map;

public record RunSummary(
        SettlementRun run,
        Map<Result, Integer> outcomes,
        Map<Result, Integer> agentOutcomes,
        List<String> failures,
        List<CheckResult> checks
) {
}
