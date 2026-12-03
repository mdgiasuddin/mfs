package com.example.mfs.settlement.data;


import java.util.List;

public record RunView(
        SettlementRun run,
        List<CheckResult> reports
) {
}
