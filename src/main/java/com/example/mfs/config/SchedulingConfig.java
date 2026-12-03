package com.example.mfs.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Jobs (settlement, payout worker, partition maintenance) only run when enabled.
 * In a multi-node deployment guard them with a distributed lock (e.g. ShedLock);
 * correctness does not depend on it (all steps are idempotent), only efficiency.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "mfs.scheduling.enabled", havingValue = "true")
public class SchedulingConfig {
}
