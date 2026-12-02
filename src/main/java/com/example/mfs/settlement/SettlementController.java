package com.example.mfs.settlement;

import com.example.mfs.common.ApiException;
import com.example.mfs.payout.PayoutService;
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

    private final SettlementService settlement;
    private final ReconciliationService reconciliation;
    private final PayoutService payouts;

    public SettlementController(SettlementService settlement, ReconciliationService reconciliation,
                                PayoutService payouts) {
        this.settlement = settlement;
        this.reconciliation = reconciliation;
        this.payouts = payouts;
    }

    /**
     * Runs (or resumes) settlement for a date. Idempotent.
     */
    @PostMapping("/settlement/runs/{date}")
    public SettlementService.RunSummary run(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return settlement.run(date);
    }

    public record RunView(SettlementRun run, List<ReconciliationService.CheckResult> reports) {
    }

    @GetMapping("/settlement/runs/{date}")
    public RunView get(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        SettlementRun run = settlement.findRun(date)
                .orElseThrow(() -> ApiException.notFound("RUN_NOT_FOUND", "No settlement run for " + date));
        return new RunView(run, reconciliation.reports(run.id()));
    }

    public record BankStatement(@NotNull @PositiveOrZero BigDecimal total, String fileRef) {
    }

    @PostMapping("/settlement/runs/{date}/bank-statement")
    public ReconciliationService.CheckResult bankStatement(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @Valid @RequestBody BankStatement body) {
        return reconciliation.reconcileBankStatement(date, body.total(), body.fileRef());
    }

    @PostMapping("/payouts/process")
    public PayoutService.ProcessSummary processPayouts() {
        return payouts.processDue();
    }
}
