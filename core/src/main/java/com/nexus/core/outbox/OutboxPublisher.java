package com.nexus.core.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Polling transactional outbox publisher using PostgreSQL FOR UPDATE SKIP LOCKED.
 * Safe across multiple Core replicas and resilient to Kafka outages (rows stay PENDING until ACK).
 */
@Component
@ConditionalOnProperty(name = "nexus.outbox.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final int batchSize;
    private final Counter publishedCounter;
    private final Counter failedCounter;

    public OutboxPublisher(JdbcClient jdbc,
                           KafkaTemplate<String, String> kafka,
                           TransactionTemplate tx,
                           MeterRegistry meterRegistry,
                           @Value("${nexus.outbox.batch-size:50}") int batchSize) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
        this.batchSize = batchSize;
        this.publishedCounter = Counter.builder("nexus.outbox.published").register(meterRegistry);
        this.failedCounter = Counter.builder("nexus.outbox.failed").register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${nexus.outbox.poll-interval-ms:500}")
    public void publishPending() {
        List<OutboxRow> rows = tx.execute(status -> jdbc.sql("""
                SELECT id, topic, partition_key, payload::text AS payload_text
                FROM core.outbox_event
                WHERE status = 'PENDING'
                ORDER BY created_at, id
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
                """)
                .param("limit", batchSize)
                .query((rs, i) -> new OutboxRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("topic"),
                        rs.getString("partition_key"),
                        rs.getString("payload_text")))
                .list());

        if (rows == null || rows.isEmpty()) {
            return;
        }

        for (OutboxRow row : rows) {
            try {
                kafka.send(row.topic(), row.partitionKey(), row.payload()).get(5, TimeUnit.SECONDS);
                tx.executeWithoutResult(status -> jdbc.sql("""
                        UPDATE core.outbox_event
                        SET status = 'PUBLISHED', published_at = :now, attempts = attempts + 1, last_error = NULL
                        WHERE id = :id
                        """)
                        .param("now", Timestamp.from(Instant.now()))
                        .param("id", row.id())
                        .update());
                publishedCounter.increment();
            } catch (Exception ex) {
                failedCounter.increment();
                log.warn("Outbox publish deferred for event {} (topic={}): {}", row.id(), row.topic(), ex.getMessage());
                tx.executeWithoutResult(status -> jdbc.sql("""
                        UPDATE core.outbox_event
                        SET attempts = attempts + 1, last_error = :err
                        WHERE id = :id
                        """)
                        .param("err", truncate(ex.getMessage(), 500))
                        .param("id", row.id())
                        .update());
                // Stop draining current batch during broker outage to avoid hammering logs/DB
                break;
            }
        }
    }

    public long countPending() {
        return jdbc.sql("SELECT COUNT(*) FROM core.outbox_event WHERE status = 'PENDING'")
                .query(Long.class).single();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "unknown";
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        return bytes.length <= max ? s : s.substring(0, Math.min(s.length(), max));
    }

    private record OutboxRow(UUID id, String topic, String partitionKey, String payload) {}
}
