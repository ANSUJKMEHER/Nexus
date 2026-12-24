package com.nexus.distribution.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.distribution.channel.ChannelAdapterRouter;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Isolated per-channel async dispatcher with single-flight leases.
 * - Claims rows with FOR UPDATE SKIP LOCKED + lease_until (releases DB connection BEFORE HTTP call!)
 * - Applies per-channel Resilience4j CircuitBreaker + RateLimiter + Bulkhead
 * - Advances acked_version ONLY if desired_version == sent_version (otherwise keeps PENDING!)
 */
@Component
public class ChannelSyncDispatcher {
    private static final Logger log = LoggerFactory.getLogger(ChannelSyncDispatcher.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ChannelAdapterRouter router;
    private final CircuitBreakerRegistry circuitBreakers;
    private final RateLimiterRegistry rateLimiters;
    private final BulkheadRegistry bulkheads;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final int batchSize;
    private final int leaseSeconds;
    private final int maxAttempts;
    private final Counter syncSuccess;
    private final Counter syncFailure;
    private final ExecutorService channelPool = Executors.newVirtualThreadPerTaskExecutor();

    public ChannelSyncDispatcher(JdbcClient jdbc,
                                 TransactionTemplate tx,
                                 ChannelAdapterRouter router,
                                 CircuitBreakerRegistry circuitBreakers,
                                 RateLimiterRegistry rateLimiters,
                                 BulkheadRegistry bulkheads,
                                 ObjectMapper mapper,
                                 MeterRegistry meterRegistry,
                                 Clock clock,
                                 @Value("${nexus.dispatcher.batch-size:20}") int batchSize,
                                 @Value("${nexus.dispatcher.lease-seconds:30}") int leaseSeconds,
                                 @Value("${nexus.dispatcher.max-attempts:6}") int maxAttempts) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.router = router;
        this.circuitBreakers = circuitBreakers;
        this.rateLimiters = rateLimiters;
        this.bulkheads = bulkheads;
        this.mapper = mapper;
        this.clock = clock;
        this.batchSize = batchSize;
        this.leaseSeconds = leaseSeconds;
        this.maxAttempts = maxAttempts;
        this.syncSuccess = Counter.builder("nexus.distribution.sync.success").register(meterRegistry);
        this.syncFailure = Counter.builder("nexus.distribution.sync.failure").register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${nexus.dispatcher.poll-interval-ms:500}")
    public void dispatchAllChannels() {
        for (String channelCode : InventoryEventConsumer.ACTIVE_CHANNELS) {
            channelPool.submit(() -> dispatchChannel(channelCode));
        }
    }

    private void dispatchChannel(String channelCode) {
        CircuitBreaker cb = circuitBreakers.circuitBreaker(channelCode);
        if (cb.getState() == CircuitBreaker.State.OPEN) {
            return; // Fast-fail without burning lease updates or thread time
        }
        List<SyncRow> claimed = claimBatch(channelCode);
        for (SyncRow row : claimed) {
            executeOne(cb, row);
        }
    }

    private List<SyncRow> claimBatch(String channelCode) {
        Instant now = clock.instant();
        Instant leaseUntil = now.plus(Duration.ofSeconds(leaseSeconds));
        return tx.execute(status -> {
            List<SyncRow> rows = jdbc.sql("""
                    SELECT channel_code, room_type_id, stay_date, property_id,
                           desired_version, desired_available, desired_min_los, desired_stop_sell, attempt_count
                    FROM distribution.channel_sync_state
                    WHERE channel_code = :ch
                      AND sync_status IN ('PENDING', 'RETRYING')
                      AND next_attempt_at <= :now
                      AND (lease_until IS NULL OR lease_until <= :now)
                    ORDER BY next_attempt_at, updated_at
                    LIMIT :lim
                    FOR UPDATE SKIP LOCKED
                    """)
                    .param("ch", channelCode)
                    .param("now", Timestamp.from(now))
                    .param("lim", batchSize)
                    .query((rs, i) -> new SyncRow(
                            rs.getString("channel_code"),
                            rs.getObject("room_type_id", UUID.class),
                            rs.getDate("stay_date").toLocalDate(),
                            rs.getObject("property_id", UUID.class),
                            rs.getLong("desired_version"),
                            rs.getInt("desired_available"),
                            rs.getInt("desired_min_los"),
                            rs.getBoolean("desired_stop_sell"),
                            rs.getInt("attempt_count")))
                    .list();

            for (SyncRow r : rows) {
                jdbc.sql("""
                        UPDATE distribution.channel_sync_state
                        SET lease_until = :lease
                        WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                        """)
                        .param("lease", Timestamp.from(leaseUntil))
                        .param("ch", r.channelCode())
                        .param("rt", r.roomTypeId())
                        .param("d", Date.valueOf(r.stayDate()))
                        .update();
            }
            return rows;
        });
    }

    private void executeOne(CircuitBreaker cb, SyncRow row) {
        RateLimiter rl = rateLimiters.rateLimiter(row.channelCode());
        Bulkhead bh = bulkheads.bulkhead(row.channelCode());

        try {
            Runnable call = CircuitBreaker.decorateRunnable(cb,
                    RateLimiter.decorateRunnable(rl,
                            Bulkhead.decorateRunnable(bh, () ->
                                    router.pushAri(new ChannelAdapterRouter.PushCommand(
                                            row.channelCode(), row.propertyId(), row.roomTypeId(), row.stayDate(),
                                            row.desiredVersion(), row.desiredAvailable(), row.desiredMinLos(), row.desiredStopSell())))));
            call.run();

            tx.executeWithoutResult(status -> jdbc.sql("""
                    UPDATE distribution.channel_sync_state
                    SET acked_version = GREATEST(acked_version, :ver),
                        sync_status = CASE WHEN desired_version = :ver THEN 'SYNCED' ELSE 'PENDING' END,
                        attempt_count = CASE WHEN desired_version = :ver THEN 0 ELSE attempt_count END,
                        lease_until = NULL,
                        last_error = NULL,
                        last_synced_at = :now,
                        updated_at = :now
                    WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                    """)
                    .param("ver", row.desiredVersion())
                    .param("now", Timestamp.from(clock.instant()))
                    .param("ch", row.channelCode())
                    .param("rt", row.roomTypeId())
                    .param("d", Date.valueOf(row.stayDate()))
                    .update());
            syncSuccess.increment();
        } catch (Throwable ex) {
            syncFailure.increment();
            handleFailure(row, ex);
        }
    }

    private void handleFailure(SyncRow row, Throwable ex) {
        int attempts = row.attemptCount() + 1;
        boolean nonRetryable = ChannelAdapterRouter.isNonRetryable(ex);
        boolean exhausted = nonRetryable || attempts >= maxAttempts;
        Instant now = clock.instant();
        String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();

        tx.executeWithoutResult(status -> {
            if (exhausted) {
                jdbc.sql("""
                        UPDATE distribution.channel_sync_state
                        SET sync_status = 'DEAD', attempt_count = :attempts, lease_until = NULL,
                            last_error = :err, updated_at = :now
                        WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                        """)
                        .param("attempts", attempts)
                        .param("err", errMsg)
                        .param("now", Timestamp.from(now))
                        .param("ch", row.channelCode())
                        .param("rt", row.roomTypeId())
                        .param("d", Date.valueOf(row.stayDate()))
                        .update();

                try {
                    String payload = mapper.writeValueAsString(Map.of(
                            "channelCode", row.channelCode(),
                            "roomTypeId", row.roomTypeId().toString(),
                            "stayDate", row.stayDate().toString(),
                            "version", row.desiredVersion(),
                            "availableQty", row.desiredAvailable(),
                            "stopSell", row.desiredStopSell()
                    ));
                    jdbc.sql("""
                            INSERT INTO distribution.dead_letter_item
                                (id, channel_code, room_type_id, stay_date, target_version, reason_code, error_message, payload, status)
                            VALUES (:id, :ch, :rt, :d, :ver, :reason, :err, CAST(:payload AS jsonb), 'OPEN')
                            """)
                            .param("id", UUID.randomUUID())
                            .param("ch", row.channelCode())
                            .param("rt", row.roomTypeId())
                            .param("d", Date.valueOf(row.stayDate()))
                            .param("ver", row.desiredVersion())
                            .param("reason", nonRetryable ? "NON_RETRYABLE" : "MAX_RETRIES")
                            .param("err", errMsg)
                            .param("payload", payload)
                            .update();
                } catch (Exception jsonEx) {
                    log.error("Failed to write DLQ payload", jsonEx);
                }
            } else {
                long delayMs = BackoffPolicy.computeJitteredDelayMillis(attempts);
                jdbc.sql("""
                        UPDATE distribution.channel_sync_state
                        SET sync_status = 'RETRYING', attempt_count = :attempts,
                            next_attempt_at = :nextAt, lease_until = NULL,
                            last_error = :err, updated_at = :now
                        WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                        """)
                        .param("attempts", attempts)
                        .param("nextAt", Timestamp.from(now.plusMillis(delayMs)))
                        .param("err", errMsg)
                        .param("now", Timestamp.from(now))
                        .param("ch", row.channelCode())
                        .param("rt", row.roomTypeId())
                        .param("d", Date.valueOf(row.stayDate()))
                        .update();
            }
        });
    }

    private record SyncRow(String channelCode, UUID roomTypeId, LocalDate stayDate, UUID propertyId,
                           long desiredVersion, int desiredAvailable, int desiredMinLos,
                           boolean desiredStopSell, int attemptCount) {}
}
