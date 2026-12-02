package com.example.mfs.settlement;

import com.example.mfs.MfsProperties;
import com.example.mfs.payout.PayoutService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

@Component
@ConditionalOnProperty(name = "mfs.scheduling.enabled", havingValue = "true")
public class SettlementJobs {

    private final SettlementService settlement;
    private final PayoutService payouts;
    private final MfsProperties props;

    public SettlementJobs(SettlementService settlement, PayoutService payouts, MfsProperties props) {
        this.settlement = settlement;
        this.payouts = payouts;
        this.props = props;
    }

    @Scheduled(cron = "${mfs.settlement.cron}", zone = "${mfs.zone}")
    public void dailySettlement() {
        settlement.run(LocalDate.now(props.zone()));
    }

    @Scheduled(fixedDelayString = "${mfs.payout.poll-delay}")
    public void payoutWorker() {
        payouts.processDue();
    }
}
