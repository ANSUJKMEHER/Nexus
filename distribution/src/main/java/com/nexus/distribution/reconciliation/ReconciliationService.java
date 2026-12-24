package com.nexus.distribution.reconciliation;

import com.nexus.distribution.channel.ChannelAdapterRouter;
import com.nexus.distribution.sync.InventoryEventConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Automated fenced reconciliation engine.
 * - Uses PostgreSQL advisory lock so concurrent runs for the same channel never overlap.
 * - Fetches authoritative snapshots from Core's internal HTTP API (strict schema boundary!).
 * - Compares Core state vs external channel state and queues version-fenced repairs on drift.
 */
@Service
public class ReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RestClient restClient;
    private final ChannelAdapterRouter router;
    private final InventoryEventConsumer coalescer;
    private final Clock clock;
    private final String coreBaseUrl;
    private final String internalToken;
    private final int horizonDays;

    public ReconciliationService(JdbcClient jdbc,
                                 TransactionTemplate tx,
                                 RestClient restClient,
                                 ChannelAdapterRouter router,
                                 InventoryEventConsumer coalescer,
                                 Clock clock,
                                 @Value("${nexus.core-base-url}") String coreBaseUrl,
                                 @Value("${nexus.internal-token}") String internalToken,
                                 @Value("${nexus.reconciliation.horizon-days:14}") int horizonDays) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.restClient = restClient;
        this.router = router;
        this.coalescer = coalescer;
        this.clock = clock;
        this.coreBaseUrl = coreBaseUrl;
        this.internalToken = internalToken;
        this.horizonDays = horizonDays;
    }

    public record CoreSnapshotItem(UUID propertyId, UUID roomTypeId, LocalDate stayDate,
                                   int availableQty, int minLos, boolean stopSell, long version) {}
    public record ReconciliationRunView(UUID id, String channelCode, String status, int checkedCount,
                                        int driftCount, int repairedCount, String errorMessage,
                                        Instant startedAt, Instant finishedAt) {}

    @Scheduled(fixedDelayString = "${nexus.reconciliation.interval-ms:60000}", initialDelay = 15000)
    public void scheduledReconcileAll() {
        for (String channel : InventoryEventConsumer.ACTIVE_CHANNELS) {
            try {
                runForChannel(channel);
            } catch (Exception ex) {
                log.warn("Scheduled reconciliation skipped/failed for {}: {}", channel, ex.getMessage());
            }
        }
    }

    public ReconciliationRunView runForChannel(String channelCode) {
        long lockKey = ("nexus-recon-" + channelCode).hashCode();
        Boolean acquired = tx.execute(status ->
                jdbc.sql("SELECT pg_try_advisory_lock(:key)").param("key", lockKey).query(Boolean.class).single());
        if (!Boolean.TRUE.equals(acquired)) {
            throw new IllegalStateException("Reconciliation already running for " + channelCode);
        }

        UUID runId = UUID.randomUUID();
        Instant startedAt = clock.instant();
        jdbc.sql("""
                INSERT INTO distribution.reconciliation_run (id, channel_code, status, started_at)
                VALUES (:id, :ch, 'RUNNING', :now)
                """)
                .param("id", runId)
                .param("ch", channelCode)
                .param("now", Timestamp.from(startedAt))
                .update();

        int checked = 0;
        int drift = 0;
        int repaired = 0;
        try {
            LocalDate from = LocalDate.now(clock);
            LocalDate to = from.plusDays(horizonDays);
            List<CoreSnapshotItem> snapshot = restClient.get()
                    .uri(coreBaseUrl + "/internal/v1/inventory-snapshot?from={from}&to={to}", from, to)
                    .header("X-Internal-Token", internalToken)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});

            if (snapshot != null) {
                for (CoreSnapshotItem item : snapshot) {
                    checked++;
                    int expected = Math.max(0, item.availableQty());
                    try {
                        Integer remote = router.fetchChannelAvailability(channelCode, item.roomTypeId(), item.stayDate());
                        if (remote == null || remote != expected) {
                            drift++;
                            // Fence against overwriting newer live updates already queued in channel_sync_state
                            Long currentDesired = jdbc.sql("""
                                    SELECT desired_version FROM distribution.channel_sync_state
                                    WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                                    """)
                                    .param("ch", channelCode)
                                    .param("rt", item.roomTypeId())
                                    .param("d", Date.valueOf(item.stayDate()))
                                    .query(Long.class)
                                    .optional()
                                    .orElse(0L);

                            if (item.version() >= currentDesired) {
                                // Re-enqueue repair push directly (even if desired_version == currentDesired)
                                forceQueueRepair(channelCode, item);
                                repaired++;
                                recordDiscrepancy(runId, item, remote, "REPAIRED");
                            } else {
                                recordDiscrepancy(runId, item, remote, "SKIPPED_STALE");
                            }
                        }
                    } catch (Exception chEx) {
                        drift++;
                        recordDiscrepancy(runId, item, null, "CHANNEL_ERROR");
                    }
                }
            }
            jdbc.sql("""
                    UPDATE distribution.reconciliation_run
                    SET status = 'COMPLETED', checked_count = :chk, drift_count = :dr, repaired_count = :rep, finished_at = :now
                    WHERE id = :id
                    """)
                    .param("chk", checked).param("dr", drift).param("rep", repaired)
                    .param("now", Timestamp.from(clock.instant())).param("id", runId).update();
        } catch (Exception ex) {
            jdbc.sql("""
                    UPDATE distribution.reconciliation_run
                    SET status = 'FAILED', error_message = :err, finished_at = :now
                    WHERE id = :id
                    """)
                    .param("err", ex.getMessage()).param("now", Timestamp.from(clock.instant())).param("id", runId).update();
            throw ex;
        } finally {
            jdbc.sql("SELECT pg_advisory_unlock(:key)").param("key", lockKey).query(Boolean.class).single();
        }
        return listRuns(10).stream().filter(r -> r.id().equals(runId)).findFirst().orElseThrow();
    }

    public List<ReconciliationRunView> listRuns(int limit) {
        return jdbc.sql("""
                SELECT id, channel_code, status, checked_count, drift_count, repaired_count,
                       error_message, started_at, finished_at
                FROM distribution.reconciliation_run
                ORDER BY started_at DESC
                LIMIT :lim
                """)
                .param("lim", limit)
                .query((rs, i) -> new ReconciliationRunView(
                        rs.getObject("id", UUID.class),
                        rs.getString("channel_code"),
                        rs.getString("status"),
                        rs.getInt("checked_count"),
                        rs.getInt("drift_count"),
                        rs.getInt("repaired_count"),
                        rs.getString("error_message"),
                        rs.getTimestamp("started_at").toInstant(),
                        rs.getTimestamp("finished_at") != null ? rs.getTimestamp("finished_at").toInstant() : null))
                .list();
    }

    private void forceQueueRepair(String channelCode, CoreSnapshotItem item) {
        coalescer.upsertDesiredState(channelCode, item.propertyId(), item.roomTypeId(), item.stayDate(),
                item.version(), item.availableQty(), item.minLos(), item.stopSell());
        jdbc.sql("""
                UPDATE distribution.channel_sync_state
                SET sync_status = 'PENDING', attempt_count = 0, next_attempt_at = :now, updated_at = :now
                WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                  AND desired_version <= :ver
                """)
                .param("now", Timestamp.from(clock.instant()))
                .param("ch", channelCode)
                .param("rt", item.roomTypeId())
                .param("d", Date.valueOf(item.stayDate()))
                .param("ver", item.version())
                .update();
    }

    private void recordDiscrepancy(UUID runId, CoreSnapshotItem item, Integer channelAvail, String action) {
        jdbc.sql("""
                INSERT INTO distribution.reconciliation_discrepancy
                    (id, run_id, room_type_id, stay_date, core_version, core_available, channel_available, action)
                VALUES (:id, :runId, :rt, :d, :ver, :coreAvail, :chAvail, :action)
                """)
                .param("id", UUID.randomUUID())
                .param("runId", runId)
                .param("rt", item.roomTypeId())
                .param("d", Date.valueOf(item.stayDate()))
                .param("ver", item.version())
                .param("coreAvail", Math.max(0, item.availableQty()))
                .param("chAvail", channelAvail)
                .param("action", action)
                .update();
    }
}
