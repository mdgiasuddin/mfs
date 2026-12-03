package com.example.mfs.settlement.data;

import java.math.BigDecimal;
import java.util.Map;

public record CheckResult(
        String checkName,
        BigDecimal expected,
        BigDecimal actual,
        boolean passed,
        Map<String, Object> details
) {
}
