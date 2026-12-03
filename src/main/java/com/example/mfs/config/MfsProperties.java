package com.example.mfs.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.time.ZoneId;

@ConfigurationProperties(prefix = "mfs")
public record MfsProperties(
        ZoneId zone,
        String currency,
        Settlement settlement,
        Payout payout,
        Maintenance maintenance
) {

    /**
     * parallelism: merchants settled concurrently (each holds one DB connection).
     */
    public record Settlement(
            Duration safetyLag,
            String cron,
            int parallelism
    ) {
    }

    public record Payout(
            Duration pollDelay,
            int batchSize,
            int maxAttempts,
            Duration retryBackoff,
            Duration sentTimeout,
            String stubMode
    ) {
    }

    /**
     * partitionDaysAhead: daily partitions kept created ahead of today (UTC).
     */
    public record Maintenance(
            int partitionDaysAhead,
            String cron
    ) {
    }
}
