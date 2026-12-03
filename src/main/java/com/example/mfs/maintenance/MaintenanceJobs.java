package com.example.mfs.maintenance;

import com.example.mfs.config.MfsProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

import static java.time.ZoneOffset.UTC;

/**
 * Keeps daily partitions created ahead of time and purges expired idempotency keys.
 */
@Slf4j
@Component
public class MaintenanceJobs {

    private final JdbcClient jdbc;
    private final MfsProperties props;

    public MaintenanceJobs(JdbcClient jdbc, MfsProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        ensurePartitions();
    }

    @Scheduled(cron = "${mfs.maintenance.cron}", zone = "${mfs.zone}")
    public void daily() {
        ensurePartitions();
        int purged = jdbc.sql("DELETE FROM idempotency_keys WHERE expires_at < now()").update();
        log.info("Purged {} expired idempotency keys", purged);
    }

    /**
     * Partitions are UTC days: yesterday (covers clock skew around midnight) through today + N.
     */
    public void ensurePartitions() {
        LocalDate from = LocalDate.now(UTC).minusDays(1);
        int days = props.maintenance().partitionDaysAhead() + 2;
        for (String table : new String[]{"transactions", "ledger_entries"}) {
            int created = jdbc.sql("SELECT ensure_daily_partitions(:t, :d, :n)")
                    .param("t", table).param("d", from).param("n", days)
                    .query(Integer.class).single();
            if (created > 0) {
                log.info("Created {} partition(s) for {}", created, table);
            }
        }
    }
}
