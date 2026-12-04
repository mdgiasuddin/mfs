package com.example.mfs.settlement;

import com.example.mfs.config.MfsProperties;
import com.example.mfs.payout.PayoutService;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

@Component
@ConditionalOnProperty(name = "mfs.scheduling.enabled", havingValue = "true")
public class SettlementJobs {

    private final SettlementService settlementService;
    private final PayoutService payoutService;
    private final MfsProperties props;

    public SettlementJobs(
            SettlementService settlementService,
            PayoutService payoutService,
            MfsProperties props
    ) {
        this.settlementService = settlementService;
        this.payoutService = payoutService;
        this.props = props;
    }

    @Scheduled(cron = "${mfs.settlement.cron}", zone = "${mfs.zone}")
    @SchedulerLock(name = "daily-settlement", lockAtMostFor = "PT30M", lockAtLeastFor = "PT20S")
    public void dailySettlement() {
        settlementService.run(LocalDate.now(props.zone()));
    }


    @Scheduled(fixedDelayString = "${mfs.payout.poll-delay}")
    @SchedulerLock(name = "payout-worker", lockAtMostFor = "PT30M", lockAtLeastFor = "PT20S")
    public void payoutWorker() {
        payoutService.processDue();
    }
}
