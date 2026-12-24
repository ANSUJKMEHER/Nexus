package com.nexus.core.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Prevents unbounded heap growth on append-only operational tables
 * (published outbox events and expired idempotency keys).
 */
@Component
public class OutboxRetentionJob {
    private static final Logger log = LoggerFactory.getLogger(OutboxRetentionJob.class);

    private final JdbcClient jdbc;
    private final Clock clock;

    public OutboxRetentionJob(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Scheduled(cron = "0 15 * * * *")
    @Transactional
    public void pruneExpiredRows() {
        Instant now = clock.instant();
        int prunedOutbox = jdbc.sql("""
                DELETE FROM core.outbox_event
                WHERE status = 'PUBLISHED' AND published_at < :cutoff
                """)
                .param("cutoff", Timestamp.from(now.minus(Duration.ofDays(7))))
                .update();

        int prunedIdem = jdbc.sql("""
                DELETE FROM core.idempotency_key WHERE expires_at < :now
                """)
                .param("now", Timestamp.from(now))
                .update();

        if (prunedOutbox > 0 || prunedIdem > 0) {
            log.info("Retention pruned {} published outbox rows and {} expired idempotency keys",
                    prunedOutbox, prunedIdem);
        }
    }
}
