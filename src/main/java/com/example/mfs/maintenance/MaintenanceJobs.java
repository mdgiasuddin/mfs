package com.example.mfs.maintenance;

import com.example.mfs.config.MfsProperties;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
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

    private static final int BATCH = 10_000;

    public MaintenanceJobs(JdbcClient jdbc, MfsProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        ensurePartitions();
    }

    @SchedulerLock(name = "ensure-partitions", lockAtMostFor = "PT30M", lockAtLeastFor = "PT20S")
    @Scheduled(cron = "${mfs.maintenance.cron}", zone = "${mfs.zone}")
    public void daily() {
        ensurePartitions();
    }

    @SchedulerLock(name = "purge-expired-idempotency-keys", lockAtMostFor = "PT30M", lockAtLeastFor = "PT20S")
    @Scheduled(cron = "${mfs.maintenance.purge-expired-idempotency-keys-cron}")
    public void purgeExpiredIdempotencyKeys() throws InterruptedException {
        int total = 0, n;
        do {
            n = jdbc.sql("""
                            DELETE FROM idempotency_keys
                            WHERE ctid IN (
                                SELECT ctid FROM idempotency_keys
                                WHERE expires_at < now()
                                LIMIT :batch
                                FOR UPDATE SKIP LOCKED)
                            """)
                    .param("batch", BATCH)
                    .update();
            total += n;
            if (n > 0) Thread.sleep(100);   // let vacuum and replicas breathe
        } while (n == BATCH);

        log.info("Purged {} expired idempotency keys", total);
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
