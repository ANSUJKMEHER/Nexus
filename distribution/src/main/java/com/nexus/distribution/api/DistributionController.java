package com.nexus.distribution.api;

import com.nexus.distribution.reconciliation.ReconciliationService;
import com.nexus.distribution.sync.InventoryEventConsumer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/v1")
public class DistributionController {
    private final JdbcClient jdbc;
    private final CircuitBreakerRegistry circuitBreakers;
    private final ReconciliationService reconciliation;

    public DistributionController(JdbcClient jdbc,
                                  CircuitBreakerRegistry circuitBreakers,
                                  ReconciliationService reconciliation) {
        this.jdbc = jdbc;
        this.circuitBreakers = circuitBreakers;
        this.reconciliation = reconciliation;
    }

    public record ChannelHealthView(String channelCode, String circuitState, long synced,
                                    long pending, long retrying, long dead, long maxVersionLag) {}
    public record SyncRowView(String channelCode, UUID roomTypeId, LocalDate stayDate, long desiredVersion,
                              long ackedVersion, int desiredAvailable, boolean desiredStopSell,
                              String syncStatus, int attemptCount, String lastError, Instant lastSyncedAt) {}
    public record DeadLetterView(UUID id, String channelCode, UUID roomTypeId, LocalDate stayDate,
                                 Long targetVersion, String reasonCode, String errorMessage,
                                 String status, String replayedBy, Instant createdAt) {}

    @GetMapping("/channels/health")
    public List<ChannelHealthView> channelHealth() {
        return InventoryEventConsumer.ACTIVE_CHANNELS.stream().map(ch -> {
            var stats = jdbc.sql("""
                    SELECT
                      COUNT(*) FILTER (WHERE sync_status = 'SYNCED')   AS synced,
                      COUNT(*) FILTER (WHERE sync_status = 'PENDING')  AS pending,
                      COUNT(*) FILTER (WHERE sync_status = 'RETRYING') AS retrying,
                      COUNT(*) FILTER (WHERE sync_status = 'DEAD')     AS dead,
                      COALESCE(MAX(GREATEST(0, desired_version - acked_version)), 0) AS lag
                    FROM distribution.channel_sync_state
                    WHERE channel_code = :ch
                    """)
                    .param("ch", ch)
                    .query((rs, i) -> new long[]{
                            rs.getLong("synced"), rs.getLong("pending"),
                            rs.getLong("retrying"), rs.getLong("dead"), rs.getLong("lag")
                    })
                    .single();
            String state = circuitBreakers.circuitBreaker(ch).getState().name();
            return new ChannelHealthView(ch, state, stats[0], stats[1], stats[2], stats[3], stats[4]);
        }).toList();
    }

    @GetMapping("/channels/{channelCode}/sync-status")
    public List<SyncRowView> syncStatus(@PathVariable String channelCode) {
        return jdbc.sql("""
                SELECT channel_code, room_type_id, stay_date, desired_version, acked_version,
                       desired_available, desired_stop_sell, sync_status, attempt_count, last_error, last_synced_at
                FROM distribution.channel_sync_state
                WHERE channel_code = :ch
                ORDER BY updated_at DESC
                LIMIT 100
                """)
                .param("ch", channelCode.toUpperCase())
                .query((rs, i) -> new SyncRowView(
                        rs.getString("channel_code"),
                        rs.getObject("room_type_id", UUID.class),
                        rs.getDate("stay_date").toLocalDate(),
                        rs.getLong("desired_version"),
                        rs.getLong("acked_version"),
                        rs.getInt("desired_available"),
                        rs.getBoolean("desired_stop_sell"),
                        rs.getString("sync_status"),
                        rs.getInt("attempt_count"),
                        rs.getString("last_error"),
                        rs.getTimestamp("last_synced_at") != null ? rs.getTimestamp("last_synced_at").toInstant() : null))
                .list();
    }

    @PostMapping("/reconciliations/trigger")
    public ResponseEntity<?> triggerReconciliation(@RequestParam String channelCode) {
        try {
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(reconciliation.runForChannel(channelCode.toUpperCase()));
        } catch (IllegalStateException busy) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", busy.getMessage()));
        }
    }

    @GetMapping("/reconciliations")
    public List<ReconciliationService.ReconciliationRunView> listReconciliations() {
        return reconciliation.listRuns(30);
    }

    @GetMapping("/dead-letters")
    public List<DeadLetterView> listDeadLetters() {
        return jdbc.sql("""
                SELECT id, channel_code, room_type_id, stay_date, target_version,
                       reason_code, error_message, status, replayed_by, created_at
                FROM distribution.dead_letter_item
                ORDER BY created_at DESC
                LIMIT 100
                """)
                .query((rs, i) -> new DeadLetterView(
                        rs.getObject("id", UUID.class),
                        rs.getString("channel_code"),
                        rs.getObject("room_type_id", UUID.class),
                        rs.getDate("stay_date") != null ? rs.getDate("stay_date").toLocalDate() : null,
                        (Long) rs.getObject("target_version"),
                        rs.getString("reason_code"),
                        rs.getString("error_message"),
                        rs.getString("status"),
                        rs.getString("replayed_by"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    @PostMapping("/admin/dead-letters/{id}/replay")
    public ResponseEntity<?> replayDeadLetter(@PathVariable UUID id,
                                              @RequestParam(defaultValue = "ops-admin") String actor) {
        var row = jdbc.sql("""
                SELECT channel_code, room_type_id, stay_date, status
                FROM distribution.dead_letter_item WHERE id = :id
                """)
                .param("id", id)
                .query((rs, i) -> new Object[]{
                        rs.getString("channel_code"),
                        rs.getObject("room_type_id", UUID.class),
                        rs.getDate("stay_date"),
                        rs.getString("status")
                })
                .optional();
        if (row.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Object[] r = row.get();
        if (!"OPEN".equals(r[3])) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Dead letter already handled"));
        }
        if (r[1] != null && r[2] != null) {
            jdbc.sql("""
                    UPDATE distribution.channel_sync_state
                    SET sync_status = 'PENDING', attempt_count = 0, next_attempt_at = :now, updated_at = :now
                    WHERE channel_code = :ch AND room_type_id = :rt AND stay_date = :d
                    """)
                    .param("now", Timestamp.from(Instant.now()))
                    .param("ch", r[0])
                    .param("rt", r[1])
                    .param("d", r[2])
                    .update();
        }
        jdbc.sql("""
                UPDATE distribution.dead_letter_item
                SET status = 'REPLAYED', replayed_by = :actor, replayed_at = :now
                WHERE id = :id
                """)
                .param("actor", actor)
                .param("now", Timestamp.from(Instant.now()))
                .param("id", id)
                .update();
        return ResponseEntity.accepted().body(Map.of("id", id, "status", "REPLAYED"));
    }
}
