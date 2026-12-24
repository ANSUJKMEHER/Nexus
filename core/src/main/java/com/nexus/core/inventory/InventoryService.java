package com.nexus.core.inventory;

import com.nexus.contracts.InventoryChangedEvent;
import com.nexus.core.common.NexusException;
import com.nexus.core.outbox.OutboxWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Authoritative ARI inventory ledger.
 * Guarantees deadlock freedom by always sorting locked rows by (roomTypeId ASC, stayDate ASC).
 */
@Service
public class InventoryService {
    private final JdbcClient jdbc;
    private final OutboxWriter outbox;
    private final Clock clock;
    private final long defaultHoldTtlSeconds;

    public InventoryService(JdbcClient jdbc,
                            OutboxWriter outbox,
                            Clock clock,
                            @Value("${nexus.holds.default-ttl-seconds:600}") long defaultHoldTtlSeconds) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.clock = clock;
        this.defaultHoldTtlSeconds = defaultHoldTtlSeconds;
    }

    public record NightKey(UUID roomTypeId, LocalDate stayDate) {}
    public record NightDemand(UUID roomTypeId, LocalDate stayDate, int qty) {}
    public record HoldCreated(UUID holdId, String status, Instant expiresAt, List<NightDemand> lines) {}
    public record BulkInventoryUpdate(LocalDate from, LocalDate to, Integer totalSellable,
                                      Integer overbookingLimit, Integer minLos, Boolean stopSell) {}
    public record InventoryDeltaResult(InventoryDayRow row, int oversellDeficit) {}

    public List<InventoryDayRow> getAvailability(UUID propertyId, LocalDate from, LocalDate to) {
        if (to.isBefore(from) || from.plusDays(90).isBefore(to)) {
            throw NexusException.unprocessable("INVALID_DATE_RANGE", "Date range must be valid and <= 90 days.");
        }
        return jdbc.sql("""
                SELECT i.id, rt.property_id, i.room_type_id, rt.code AS room_type_code, i.stay_date,
                       i.total_sellable, i.confirmed_direct, i.confirmed_channel, i.held_qty,
                       i.overbooking_limit, i.min_los, i.stop_sell, i.version
                FROM core.inventory_day i
                JOIN core.room_type rt ON rt.id = i.room_type_id
                WHERE rt.property_id = :pid AND i.stay_date BETWEEN :from AND :to
                ORDER BY rt.code, i.stay_date
                """)
                .param("pid", propertyId)
                .param("from", Date.valueOf(from))
                .param("to", Date.valueOf(to))
                .query(this::mapRow)
                .list();
    }

    public List<InventoryDayRow> getSnapshot(LocalDate from, LocalDate to) {
        return jdbc.sql("""
                SELECT i.id, rt.property_id, i.room_type_id, rt.code AS room_type_code, i.stay_date,
                       i.total_sellable, i.confirmed_direct, i.confirmed_channel, i.held_qty,
                       i.overbooking_limit, i.min_los, i.stop_sell, i.version
                FROM core.inventory_day i
                JOIN core.room_type rt ON rt.id = i.room_type_id
                WHERE i.stay_date BETWEEN :from AND :to
                ORDER BY i.room_type_id, i.stay_date
                """)
                .param("from", Date.valueOf(from))
                .param("to", Date.valueOf(to))
                .query(this::mapRow)
                .list();
    }

    @Transactional
    public List<InventoryDayRow> bulkUpdateInventory(UUID roomTypeId, BulkInventoryUpdate req, Long expectedVersion) {
        if (req.to().isBefore(req.from()) || req.from().plusDays(180).isBefore(req.to())) {
            throw NexusException.unprocessable("INVALID_DATE_RANGE", "Update range must be valid and <= 180 days.");
        }
        List<InventoryDayRow> updated = new ArrayList<>();
        List<LocalDate> dates = req.from().datesUntil(req.to().plusDays(1)).toList();

        for (LocalDate date : dates) {
            InventoryDayRow existing = lockRow(roomTypeId, date);
            if (expectedVersion != null && dates.size() == 1 && existing.version() != expectedVersion) {
                throw NexusException.preconditionFailed("STALE_VERSION",
                        "Expected version " + expectedVersion + " but current version is " + existing.version());
            }
            int newSellable = req.totalSellable() != null ? req.totalSellable() : existing.totalSellable();
            int newOverbook = req.overbookingLimit() != null ? req.overbookingLimit() : existing.overbookingLimit();
            int newMinLos = req.minLos() != null ? req.minLos() : existing.minLos();
            boolean newStopSell = req.stopSell() != null ? req.stopSell() : existing.stopSell();

            InventoryDayRow after = jdbc.sql("""
                    UPDATE core.inventory_day
                    SET total_sellable = :sellable, overbooking_limit = :overbook, min_los = :minLos,
                        stop_sell = :stopSell, version = version + 1, updated_at = :now
                    WHERE id = :id
                    RETURNING id, CAST(:pid AS uuid) AS property_id, room_type_id, CAST(:rtCode AS text) AS room_type_code, stay_date,
                              total_sellable, confirmed_direct, confirmed_channel, held_qty,
                              overbooking_limit, min_los, stop_sell, version
                    """)
                    .param("sellable", newSellable)
                    .param("overbook", newOverbook)
                    .param("minLos", newMinLos)
                    .param("stopSell", newStopSell)
                    .param("now", Timestamp.from(clock.instant()))
                    .param("id", existing.id())
                    .param("pid", existing.propertyId())
                    .param("rtCode", existing.roomTypeCode())
                    .query(this::mapRow)
                    .single();

            updated.add(after);
            emitInventoryChanged(after, "MANUAL_ARI_UPDATE");
        }
        return updated;
    }

    @Transactional
    public HoldCreated createHold(UUID propertyId, List<NightDemand> rawLines, Integer ttlSeconds) {
        if (rawLines == null || rawLines.isEmpty()) {
            throw NexusException.unprocessable("EMPTY_LINES", "At least one stay night is required.");
        }
        List<NightDemand> lines = sortDemands(rawLines);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofSeconds(ttlSeconds != null ? ttlSeconds : defaultHoldTtlSeconds));
        UUID holdId = UUID.randomUUID();

        for (NightDemand d : lines) {
            int changed = jdbc.sql("""
                    UPDATE core.inventory_day
                    SET held_qty = held_qty + :qty, version = version + 1, updated_at = :now
                    WHERE room_type_id = :rt AND stay_date = :d
                      AND stop_sell = FALSE
                      AND (total_sellable + overbooking_limit - confirmed_direct - confirmed_channel - held_qty) >= :qty
                    """)
                    .param("qty", d.qty())
                    .param("now", Timestamp.from(now))
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .update();
            if (changed == 0) {
                throw NexusException.conflict("INSUFFICIENT_INVENTORY",
                        "Room type " + d.roomTypeId() + " has insufficient availability on " + d.stayDate());
            }
            InventoryDayRow after = fetchRow(d.roomTypeId(), d.stayDate());
            emitInventoryChanged(after, "HOLD_CREATED");
        }

        jdbc.sql("""
                INSERT INTO core.inventory_hold (id, property_id, status, expires_at, created_at, updated_at)
                VALUES (:id, :pid, 'ACTIVE', :exp, :now, :now)
                """)
                .param("id", holdId)
                .param("pid", propertyId)
                .param("exp", Timestamp.from(expiresAt))
                .param("now", Timestamp.from(now))
                .update();

        for (NightDemand d : lines) {
            jdbc.sql("""
                    INSERT INTO core.inventory_hold_line (id, hold_id, room_type_id, stay_date, qty)
                    VALUES (:id, :hid, :rt, :d, :qty)
                    """)
                    .param("id", UUID.randomUUID())
                    .param("hid", holdId)
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .param("qty", d.qty())
                    .update();
        }
        return new HoldCreated(holdId, "ACTIVE", expiresAt, lines);
    }

    @Transactional
    public void releaseHold(UUID holdId) {
        Instant now = clock.instant();
        // Lock hold row first so confirm vs. release/reaper always serialize cleanly
        int claimed = jdbc.sql("""
                UPDATE core.inventory_hold SET status = 'RELEASED', updated_at = :now
                WHERE id = :id AND status = 'ACTIVE'
                """)
                .param("id", holdId)
                .param("now", Timestamp.from(now))
                .update();
        if (claimed == 0) {
            return;
        }
        List<NightDemand> lines = loadHoldLinesSorted(holdId);
        for (NightDemand d : lines) {
            jdbc.sql("""
                    UPDATE core.inventory_day
                    SET held_qty = GREATEST(0, held_qty - :qty), version = version + 1, updated_at = :now
                    WHERE room_type_id = :rt AND stay_date = :d
                    """)
                    .param("qty", d.qty())
                    .param("now", Timestamp.from(now))
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .update();
            emitInventoryChanged(fetchRow(d.roomTypeId(), d.stayDate()), "HOLD_RELEASED");
        }
    }

    /**
     * Atomically transitions ACTIVE hold -> CONVERTED before moving held_qty into confirmed_direct.
     * Returns the converted lines so ReservationService inserts reservation_line rows inside the same tx.
     */
    public List<NightDemand> consumeHoldForDirectBooking(UUID holdId) {
        Instant now = clock.instant();
        int claimed = jdbc.sql("""
                UPDATE core.inventory_hold SET status = 'CONVERTED', updated_at = :now
                WHERE id = :id AND status = 'ACTIVE' AND expires_at > :now
                """)
                .param("id", holdId)
                .param("now", Timestamp.from(now))
                .update();
        if (claimed == 0) {
            throw NexusException.conflict("HOLD_UNAVAILABLE", "Hold does not exist, already consumed, or expired.");
        }
        List<NightDemand> lines = loadHoldLinesSorted(holdId);
        for (NightDemand d : lines) {
            jdbc.sql("""
                    UPDATE core.inventory_day
                    SET held_qty = GREATEST(0, held_qty - :qty),
                        confirmed_direct = confirmed_direct + :qty,
                        version = version + 1,
                        updated_at = :now
                    WHERE room_type_id = :rt AND stay_date = :d
                    """)
                    .param("qty", d.qty())
                    .param("now", Timestamp.from(now))
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .update();
            emitInventoryChanged(fetchRow(d.roomTypeId(), d.stayDate()), "HOLD_CONVERTED");
        }
        return lines;
    }

    public void claimDirectStrict(List<NightDemand> rawLines, String reason) {
        List<NightDemand> lines = sortDemands(rawLines);
        Instant now = clock.instant();
        // Enforce min_los hospitality ARI restriction across distinct stay nights in this reservation
        int stayLength = (int) lines.stream().map(NightDemand::stayDate).distinct().count();
        for (NightDemand d : lines) {
            Integer minLos = jdbc.sql("""
                    SELECT min_los FROM core.inventory_day
                    WHERE room_type_id = :rt AND stay_date = :d
                    """)
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .query(Integer.class)
                    .optional()
                    .orElse(1);
            if (stayLength < minLos) {
                throw NexusException.unprocessable("MIN_LOS_NOT_MET",
                        "Stay on " + d.stayDate() + " requires minimum length of stay " + minLos + " nights (got " + stayLength + ").");
            }
        }
        // Conditional atomic update ordered deterministically to eliminate deadlocks
        for (NightDemand d : lines) {
            int updated = jdbc.sql("""
                    UPDATE core.inventory_day
                    SET confirmed_direct = confirmed_direct + :qty, version = version + 1, updated_at = :now
                    WHERE room_type_id = :rt AND stay_date = :d
                      AND stop_sell = FALSE
                      AND (total_sellable + overbooking_limit - confirmed_direct - confirmed_channel - held_qty) >= :qty
                    """)
                    .param("qty", d.qty())
                    .param("now", Timestamp.from(now))
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .update();
            if (updated == 0) {
                throw NexusException.conflict("INSUFFICIENT_INVENTORY",
                        "Room type " + d.roomTypeId() + " unavailable on " + d.stayDate());
            }
            emitInventoryChanged(fetchRow(d.roomTypeId(), d.stayDate()), reason);
        }
    }

    public void releaseDirect(List<NightDemand> rawLines, String reason) {
        List<NightDemand> lines = sortDemands(rawLines);
        Instant now = clock.instant();
        for (NightDemand d : lines) {
            jdbc.sql("""
                    UPDATE core.inventory_day
                    SET confirmed_direct = GREATEST(0, confirmed_direct - :qty), version = version + 1, updated_at = :now
                    WHERE room_type_id = :rt AND stay_date = :d
                    """)
                    .param("qty", d.qty())
                    .param("now", Timestamp.from(now))
                    .param("rt", d.roomTypeId())
                    .param("d", Date.valueOf(d.stayDate()))
                    .update();
            emitInventoryChanged(fetchRow(d.roomTypeId(), d.stayDate()), reason);
        }
    }

    /**
     * Applies net deltas across union of old and new nights in canonical order.
     */
    public void applyDirectModificationDeltas(Map<NightKey, Integer> deltas) {
        List<Map.Entry<NightKey, Integer>> sorted = deltas.entrySet().stream()
                .filter(e -> e.getValue() != 0)
                .sorted(Comparator.comparing((Map.Entry<NightKey, Integer> e) -> e.getKey().roomTypeId())
                        .thenComparing(e -> e.getKey().stayDate()))
                .toList();
        Instant now = clock.instant();
        for (Map.Entry<NightKey, Integer> e : sorted) {
            int delta = e.getValue();
            if (delta > 0) {
                int updated = jdbc.sql("""
                        UPDATE core.inventory_day
                        SET confirmed_direct = confirmed_direct + :qty, version = version + 1, updated_at = :now
                        WHERE room_type_id = :rt AND stay_date = :d
                          AND stop_sell = FALSE
                          AND (total_sellable + overbooking_limit - confirmed_direct - confirmed_channel - held_qty) >= :qty
                        """)
                        .param("qty", delta)
                        .param("now", Timestamp.from(now))
                        .param("rt", e.getKey().roomTypeId())
                        .param("d", Date.valueOf(e.getKey().stayDate()))
                        .update();
                if (updated == 0) {
                    throw NexusException.conflict("INSUFFICIENT_INVENTORY",
                            "Modification failed: insufficient availability on " + e.getKey().stayDate());
                }
            } else {
                jdbc.sql("""
                        UPDATE core.inventory_day
                        SET confirmed_direct = GREATEST(0, confirmed_direct - :qty), version = version + 1, updated_at = :now
                        WHERE room_type_id = :rt AND stay_date = :d
                        """)
                        .param("qty", Math.abs(delta))
                        .param("now", Timestamp.from(now))
                        .param("rt", e.getKey().roomTypeId())
                        .param("d", Date.valueOf(e.getKey().stayDate()))
                        .update();
            }
            emitInventoryChanged(fetchRow(e.getKey().roomTypeId(), e.getKey().stayDate()), "DIRECT_MODIFY");
        }
    }

    /**
     * Force-accepts externally confirmed OTA bookings even if inventory goes negative!
     * Automatically triggers stop_sell=true when physicalNetQty drops below 0.
     */
    public List<InventoryDeltaResult> applyChannelForceAccept(Map<NightKey, Integer> deltas, String reason) {
        List<Map.Entry<NightKey, Integer>> sorted = deltas.entrySet().stream()
                .filter(e -> e.getValue() != 0)
                .sorted(Comparator.comparing((Map.Entry<NightKey, Integer> e) -> e.getKey().roomTypeId())
                        .thenComparing(e -> e.getKey().stayDate()))
                .toList();
        List<InventoryDeltaResult> results = new ArrayList<>();
        Instant now = clock.instant();
        for (Map.Entry<NightKey, Integer> e : sorted) {
            int delta = e.getValue();
            if (delta > 0) {
                jdbc.sql("""
                        UPDATE core.inventory_day
                        SET confirmed_channel = confirmed_channel + :qty,
                            version = version + 1,
                            updated_at = :now
                        WHERE room_type_id = :rt AND stay_date = :d
                        """)
                        .param("qty", delta)
                        .param("now", Timestamp.from(now))
                        .param("rt", e.getKey().roomTypeId())
                        .param("d", Date.valueOf(e.getKey().stayDate()))
                        .update();
            } else {
                jdbc.sql("""
                        UPDATE core.inventory_day
                        SET confirmed_channel = GREATEST(0, confirmed_channel - :qty),
                            version = version + 1,
                            updated_at = :now
                        WHERE room_type_id = :rt AND stay_date = :d
                        """)
                        .param("qty", Math.abs(delta))
                        .param("now", Timestamp.from(now))
                        .param("rt", e.getKey().roomTypeId())
                        .param("d", Date.valueOf(e.getKey().stayDate()))
                        .update();
            }
            InventoryDayRow row = fetchRow(e.getKey().roomTypeId(), e.getKey().stayDate());
            int deficit = 0;
            if (delta > 0 && row.physicalNetQty() < 0) {
                deficit = Math.abs(row.physicalNetQty());
                // Auto-enable stop_sell to halt further bleeding across all channels
                if (!row.stopSell()) {
                    jdbc.sql("""
                            UPDATE core.inventory_day
                            SET stop_sell = TRUE, version = version + 1, updated_at = :now
                            WHERE id = :id
                            """)
                            .param("now", Timestamp.from(now))
                            .param("id", row.id())
                            .update();
                    row = fetchRow(e.getKey().roomTypeId(), e.getKey().stayDate());
                }
            }
            emitInventoryChanged(row, deficit > 0 ? "OVERSELL_AUTO_STOP_SELL" : reason);
            results.add(new InventoryDeltaResult(row, deficit));
        }
        return results;
    }

    @Scheduled(fixedDelayString = "${nexus.holds.reaper-interval-ms:5000}")
    @Transactional
    public void expireStaleHolds() {
        Instant now = clock.instant();
        List<UUID> expiredIds = jdbc.sql("""
                SELECT id FROM core.inventory_hold
                WHERE status = 'ACTIVE' AND expires_at <= :now
                ORDER BY expires_at
                LIMIT 50
                FOR UPDATE SKIP LOCKED
                """)
                .param("now", Timestamp.from(now))
                .query(UUID.class)
                .list();

        for (UUID holdId : expiredIds) {
            jdbc.sql("UPDATE core.inventory_hold SET status = 'EXPIRED', updated_at = :now WHERE id = :id")
                    .param("now", Timestamp.from(now))
                    .param("id", holdId)
                    .update();
            for (NightDemand d : loadHoldLinesSorted(holdId)) {
                jdbc.sql("""
                        UPDATE core.inventory_day
                        SET held_qty = GREATEST(0, held_qty - :qty), version = version + 1, updated_at = :now
                        WHERE room_type_id = :rt AND stay_date = :d
                        """)
                        .param("qty", d.qty())
                        .param("now", Timestamp.from(now))
                        .param("rt", d.roomTypeId())
                        .param("d", Date.valueOf(d.stayDate()))
                        .update();
                emitInventoryChanged(fetchRow(d.roomTypeId(), d.stayDate()), "HOLD_EXPIRED");
            }
        }
    }

    private InventoryDayRow lockRow(UUID roomTypeId, LocalDate date) {
        return jdbc.sql("""
                SELECT i.id, rt.property_id, i.room_type_id, rt.code AS room_type_code, i.stay_date,
                       i.total_sellable, i.confirmed_direct, i.confirmed_channel, i.held_qty,
                       i.overbooking_limit, i.min_los, i.stop_sell, i.version
                FROM core.inventory_day i
                JOIN core.room_type rt ON rt.id = i.room_type_id
                WHERE i.room_type_id = :rt AND i.stay_date = :d
                FOR UPDATE
                """)
                .param("rt", roomTypeId)
                .param("d", Date.valueOf(date))
                .query(this::mapRow)
                .optional()
                .orElseThrow(() -> NexusException.notFound("INVENTORY_DAY_NOT_FOUND",
                        "No inventory row provisioned for roomType=" + roomTypeId + " date=" + date));
    }

    private InventoryDayRow fetchRow(UUID roomTypeId, LocalDate date) {
        return jdbc.sql("""
                SELECT i.id, rt.property_id, i.room_type_id, rt.code AS room_type_code, i.stay_date,
                       i.total_sellable, i.confirmed_direct, i.confirmed_channel, i.held_qty,
                       i.overbooking_limit, i.min_los, i.stop_sell, i.version
                FROM core.inventory_day i
                JOIN core.room_type rt ON rt.id = i.room_type_id
                WHERE i.room_type_id = :rt AND i.stay_date = :d
                """)
                .param("rt", roomTypeId)
                .param("d", Date.valueOf(date))
                .query(this::mapRow)
                .single();
    }

    private List<NightDemand> loadHoldLinesSorted(UUID holdId) {
        return jdbc.sql("""
                SELECT room_type_id, stay_date, qty FROM core.inventory_hold_line
                WHERE hold_id = :hid
                ORDER BY room_type_id, stay_date
                """)
                .param("hid", holdId)
                .query((rs, i) -> new NightDemand(
                        rs.getObject("room_type_id", UUID.class),
                        rs.getDate("stay_date").toLocalDate(),
                        rs.getInt("qty")))
                .list();
    }

    private void emitInventoryChanged(InventoryDayRow row, String reason) {
        outbox.enqueueInventoryChanged(new InventoryChangedEvent(
                row.propertyId(),
                row.roomTypeId(),
                row.stayDate(),
                row.version(),
                row.availableQty(),
                row.physicalNetQty(),
                row.totalSellable(),
                row.overbookingLimit(),
                row.minLos(),
                row.stopSell(),
                reason
        ));
    }

    public static List<NightDemand> sortDemands(List<NightDemand> raw) {
        return raw.stream()
                .sorted(Comparator.comparing(NightDemand::roomTypeId).thenComparing(NightDemand::stayDate))
                .toList();
    }

    private InventoryDayRow mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new InventoryDayRow(
                rs.getObject("id", UUID.class),
                rs.getObject("property_id", UUID.class),
                rs.getObject("room_type_id", UUID.class),
                rs.getString("room_type_code"),
                rs.getDate("stay_date").toLocalDate(),
                rs.getInt("total_sellable"),
                rs.getInt("confirmed_direct"),
                rs.getInt("confirmed_channel"),
                rs.getInt("held_qty"),
                rs.getInt("overbooking_limit"),
                rs.getInt("min_los"),
                rs.getBoolean("stop_sell"),
                rs.getLong("version")
        );
    }
}
