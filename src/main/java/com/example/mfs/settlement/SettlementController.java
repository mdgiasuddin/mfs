package com.example.mfs.settlement;

import com.example.mfs.common.ApiException;
import com.example.mfs.payout.PayoutService;
import com.example.mfs.payout.data.ProcessSummary;
import com.example.mfs.settlement.data.CheckResult;
import com.example.mfs.settlement.data.RunSummary;
import com.example.mfs.settlement.data.SettlementRun;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class SettlementController {

    private final SettlementService settlementService;
    private final ReconciliationService reconciliationService;
    private final PayoutService payoutService;

    public SettlementController(
            SettlementService settlementService,
            ReconciliationService reconciliationService,
            PayoutService payoutService
    ) {
        this.settlementService = settlementService;
        this.reconciliationService = reconciliationService;
        this.payoutService = payoutService;
    }

    /**
     * Runs (or resumes) settlement for a date. Idempotent.
     */
    @PostMapping("/settlement/runs/{date}")
    public RunSummary run(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return settlementService.run(date);
    }

    public record RunView(SettlementRun run, List<CheckResult> reports) {
    }

    @GetMapping("/settlement/runs/{date}")
    public RunView get(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        SettlementRun run = settlementService.findRun(date)
                .orElseThrow(() -> ApiException.notFound("RUN_NOT_FOUND", "No settlement run for " + date));
        return new RunView(run, reconciliationService.reports(run.id()));
    }

    public record BankStatement(@NotNull @PositiveOrZero BigDecimal total, String fileRef) {
    }

    @PostMapping("/settlement/runs/{date}/bank-statement")
    public CheckResult bankStatement(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @Valid @RequestBody BankStatement body) {
        return reconciliationService.reconcileBankStatement(date, body.total(), body.fileRef());
    }

    @PostMapping("/payouts/process")
    public ProcessSummary processPayouts() {
        return payoutService.processDue();
    }
}
