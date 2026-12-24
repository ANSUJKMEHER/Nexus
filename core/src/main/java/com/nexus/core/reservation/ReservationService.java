package com.nexus.core.reservation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.contracts.ReservationChangedEvent;
import com.nexus.core.common.IdempotencyService;
import com.nexus.core.common.NexusException;
import com.nexus.core.inventory.InventoryService;
import com.nexus.core.outbox.OutboxWriter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

@Service
public class ReservationService {
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RNG = new SecureRandom();

    private final JdbcClient jdbc;
    private final InventoryService inventory;
    private final IdempotencyService idempotency;
    private final OutboxWriter outbox;
    private final ObjectMapper mapper;
    private final Clock clock;

    public ReservationService(JdbcClient jdbc,
                              InventoryService inventory,
                              IdempotencyService idempotency,
                              OutboxWriter outbox,
                              ObjectMapper mapper,
                              Clock clock) {
        this.jdbc = jdbc;
        this.inventory = inventory;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.mapper = mapper;
        this.clock = clock;
    }

    public record LineInput(UUID roomTypeId, UUID ratePlanId, LocalDate stayDate, int qty, long unitPriceMinor, String currency) {}
    public record CreateDirectCommand(UUID propertyId, UUID holdId, String guestRef, String currency, List<LineInput> lines) {}
    public record ModifyCommand(List<LineInput> newLines, Long expectedVersion) {}
    public record LineView(UUID roomTypeId, UUID ratePlanId, LocalDate stayDate, int qty, long unitPriceMinor, String currency) {}
    public record ReservationView(UUID id, String confirmationCode, UUID propertyId, String source, UUID channelId,
                                  String guestRef, String status, long version, long totalMinor, String currency,
                                  Instant createdAt, Instant updatedAt, List<LineView> lines) {}
    public record IncidentView(UUID id, UUID reservationId, UUID channelId, UUID roomTypeId, LocalDate stayDate,
                               String incidentType, int deficitQty, String status, String resolutionType,
                               String resolutionNote, String resolvedBy, Instant createdAt, Instant resolvedAt) {}

    public record CreateResult(ReservationView reservation, boolean replayed, int httpStatus, String rawJson) {}

    @Transactional
    public CreateResult createDirectReservation(CreateDirectCommand cmd, String idempotencyKey) {
        String scope = "DIRECT_CREATE";
        String hash = idempotency.hashObject(cmd);
        var cached = idempotency.claimOrReplay(scope, idempotencyKey, hash);
        if (cached.isPresent()) {
            try {
                ReservationView view = mapper.readValue(cached.get().bodyJson(), ReservationView.class);
                return new CreateResult(view, true, cached.get().status(), cached.get().bodyJson());
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Corrupt idempotency cache", e);
            }
        }

        List<InventoryService.NightDemand> demands;
        List<LineInput> finalLines;
        if (cmd.holdId() != null) {
            demands = inventory.consumeHoldForDirectBooking(cmd.holdId());
            finalLines = demands.stream()
                    .map(d -> new LineInput(d.roomTypeId(), null, d.stayDate(), d.qty(), 0L, cmd.currency()))
                    .toList();
        } else {
            if (cmd.lines() == null || cmd.lines().isEmpty()) {
                throw NexusException.unprocessable("EMPTY_LINES", "Either holdId or reservation lines are required.");
            }
            demands = cmd.lines().stream()
                    .map(l -> new InventoryService.NightDemand(l.roomTypeId(), l.stayDate(), l.qty()))
                    .toList();
            inventory.claimDirectStrict(demands, "DIRECT_BOOKING");
            finalLines = cmd.lines();
        }

        UUID reservationId = UUID.randomUUID();
        String confirmationCode = generateConfirmationCode();
        String currency = cmd.currency() != null ? cmd.currency() : "USD";
        long totalMinor = finalLines.stream().mapToLong(l -> l.unitPriceMinor() * l.qty()).sum();
        Instant now = clock.instant();

        jdbc.sql("""
                INSERT INTO core.reservation (id, confirmation_code, property_id, source, hold_id, guest_ref, status, version, total_minor, currency, created_at, updated_at)
                VALUES (:id, :code, :pid, 'DIRECT', :hid, :guest, 'CONFIRMED', 1, :total, :cur, :now, :now)
                """)
                .param("id", reservationId)
                .param("code", confirmationCode)
                .param("pid", cmd.propertyId())
                .param("hid", cmd.holdId())
                .param("guest", cmd.guestRef())
                .param("total", totalMinor)
                .param("cur", currency)
                .param("now", Timestamp.from(now))
                .update();

        insertLines(reservationId, finalLines, currency);
        appendAuditEvent(reservationId, "CREATED", "DIRECT_API", Map.of("holdId", String.valueOf(cmd.holdId())));
        outbox.enqueueReservationChanged(new ReservationChangedEvent(
                reservationId, cmd.propertyId(), "DIRECT", null, "CONFIRMED", 1L, "CREATED"));

        ReservationView view = getReservation(reservationId);
        idempotency.complete(scope, idempotencyKey, 201, view);
        return new CreateResult(view, false, 201, null);
    }

    @Transactional
    public ReservationView modifyDirectReservation(UUID reservationId, ModifyCommand cmd) {
        ReservationView existing = lockReservation(reservationId);
        if (!"DIRECT".equals(existing.source())) {
            throw NexusException.conflict("CHANNEL_OWNED_RESERVATION", "Channel reservations must be modified via channel webhook.");
        }
        if ("CANCELLED".equals(existing.status())) {
            throw NexusException.conflict("RESERVATION_CANCELLED", "Cancelled reservations cannot be modified.");
        }
        if (cmd.expectedVersion() != null && existing.version() != cmd.expectedVersion()) {
            throw NexusException.preconditionFailed("STALE_VERSION",
                    "Expected version " + cmd.expectedVersion() + " but current is " + existing.version());
        }

        Map<InventoryService.NightKey, Integer> deltas = computeNetDeltas(existing.lines(), cmd.newLines());
        inventory.applyDirectModificationDeltas(deltas);

        Instant now = clock.instant();
        long newTotal = cmd.newLines().stream().mapToLong(l -> l.unitPriceMinor() * l.qty()).sum();
        jdbc.sql("DELETE FROM core.reservation_line WHERE reservation_id = :id").param("id", reservationId).update();
        insertLines(reservationId, cmd.newLines(), existing.currency());
        jdbc.sql("""
                UPDATE core.reservation
                SET version = version + 1, total_minor = :total, updated_at = :now
                WHERE id = :id
                """)
                .param("total", newTotal)
                .param("now", Timestamp.from(now))
                .param("id", reservationId)
                .update();

        appendAuditEvent(reservationId, "MODIFIED", "DIRECT_API", Map.of("deltaCount", deltas.size()));
        outbox.enqueueReservationChanged(new ReservationChangedEvent(
                reservationId, existing.propertyId(), "DIRECT", null, "CONFIRMED", existing.version() + 1, "MODIFIED"));
        return getReservation(reservationId);
    }

    @Transactional
    public ReservationView cancelReservation(UUID reservationId, String actor) {
        ReservationView existing = lockReservation(reservationId);
        if ("CANCELLED".equals(existing.status())) {
            return existing; // Idempotent cancel — never double-release inventory
        }

        List<InventoryService.NightDemand> lines = existing.lines().stream()
                .map(l -> new InventoryService.NightDemand(l.roomTypeId(), l.stayDate(), l.qty()))
                .toList();

        if ("DIRECT".equals(existing.source())) {
            inventory.releaseDirect(lines, "DIRECT_CANCEL");
        } else {
            Map<InventoryService.NightKey, Integer> release = new HashMap<>();
            for (var l : existing.lines()) {
                release.merge(new InventoryService.NightKey(l.roomTypeId(), l.stayDate()), -l.qty(), Integer::sum);
            }
            inventory.applyChannelForceAccept(release, "CHANNEL_CANCEL");
        }

        Instant now = clock.instant();
        jdbc.sql("""
                UPDATE core.reservation
                SET status = 'CANCELLED', version = version + 1, updated_at = :now
                WHERE id = :id
                """)
                .param("now", Timestamp.from(now))
                .param("id", reservationId)
                .update();

        appendAuditEvent(reservationId, "CANCELLED", actor, Map.of());
        outbox.enqueueReservationChanged(new ReservationChangedEvent(
                reservationId, existing.propertyId(), existing.source(), null, "CANCELLED", existing.version() + 1, "CANCELLED"));
        return getReservation(reservationId);
    }

    /**
     * Used exclusively by IngestionProcessor for externally confirmed OTA bookings.
     * Force-accepts even when stock is exhausted and records oversell_incident rows atomically!
     */
    @Transactional
    public UUID createChannelReservationForceAccept(UUID propertyId, UUID channelId, String channelCode,
                                                    String guestRef, String currency, List<LineInput> lines) {
        Map<InventoryService.NightKey, Integer> deltas = new HashMap<>();
        for (LineInput l : lines) {
            deltas.merge(new InventoryService.NightKey(l.roomTypeId(), l.stayDate()), l.qty(), Integer::sum);
        }
        var results = inventory.applyChannelForceAccept(deltas, "CHANNEL_CREATE");

        UUID reservationId = UUID.randomUUID();
        long total = lines.stream().mapToLong(l -> l.unitPriceMinor() * l.qty()).sum();
        Instant now = clock.instant();
        jdbc.sql("""
                INSERT INTO core.reservation (id, confirmation_code, property_id, source, channel_id, guest_ref, status, version, total_minor, currency, created_at, updated_at)
                VALUES (:id, :code, :pid, 'CHANNEL', :cid, :guest, 'CONFIRMED', 1, :total, :cur, :now, :now)
                """)
                .param("id", reservationId)
                .param("code", generateConfirmationCode())
                .param("pid", propertyId)
                .param("cid", channelId)
                .param("guest", guestRef)
                .param("total", total)
                .param("cur", currency)
                .param("now", Timestamp.from(now))
                .update();
        insertLines(reservationId, lines, currency);

        boolean oversold = false;
        for (var res : results) {
            if (res.oversellDeficit() > 0) {
                oversold = true;
                recordIncident(reservationId, channelId, res.row().roomTypeId(), res.row().stayDate(),
                        "OVERSELL", res.oversellDeficit());
            }
        }
        appendAuditEvent(reservationId, oversold ? "OVERSELL_DETECTED" : "CREATED", channelCode,
                Map.of("channelId", channelId.toString(), "oversold", oversold));
        outbox.enqueueReservationChanged(new ReservationChangedEvent(
                reservationId, propertyId, "CHANNEL", channelCode, "CONFIRMED", 1L, "CREATED"));
        return reservationId;
    }

    @Transactional
    public void modifyChannelReservationForceAccept(UUID reservationId, UUID channelId, String channelCode,
                                                    List<LineInput> newLines) {
        ReservationView existing = lockReservation(reservationId);
        Map<InventoryService.NightKey, Integer> deltas = computeNetDeltas(existing.lines(), newLines);
        var results = inventory.applyChannelForceAccept(deltas, "CHANNEL_MODIFY");

        jdbc.sql("DELETE FROM core.reservation_line WHERE reservation_id = :id").param("id", reservationId).update();
        insertLines(reservationId, newLines, existing.currency());
        jdbc.sql("UPDATE core.reservation SET version = version + 1, updated_at = :now WHERE id = :id")
                .param("now", Timestamp.from(clock.instant()))
                .param("id", reservationId)
                .update();

        for (var res : results) {
            if (res.oversellDeficit() > 0) {
                recordIncident(reservationId, channelId, res.row().roomTypeId(), res.row().stayDate(),
                        "OVERSELL", res.oversellDeficit());
            }
        }
        appendAuditEvent(reservationId, "MODIFIED", channelCode, Map.of("deltaCount", deltas.size()));
        outbox.enqueueReservationChanged(new ReservationChangedEvent(
                reservationId, existing.propertyId(), "CHANNEL", channelCode, existing.status(), existing.version() + 1, "MODIFIED"));
    }

    public void recordIncident(UUID reservationId, UUID channelId, UUID roomTypeId, LocalDate stayDate,
                               String incidentType, int deficitQty) {
        jdbc.sql("""
                INSERT INTO core.oversell_incident (id, reservation_id, channel_id, room_type_id, stay_date, incident_type, deficit_qty, status)
                VALUES (:id, :rid, :cid, :rt, :d, :type, :deficit, 'OPEN')
                """)
                .param("id", UUID.randomUUID())
                .param("rid", reservationId)
                .param("cid", channelId)
                .param("rt", roomTypeId)
                .param("d", stayDate != null ? Date.valueOf(stayDate) : null)
                .param("type", incidentType)
                .param("deficit", deficitQty)
                .update();
    }

    public List<ReservationView> listReservations(UUID propertyId, int limit) {
        String sql = propertyId != null
                ? "SELECT id FROM core.reservation WHERE property_id = :pid ORDER BY created_at DESC LIMIT :lim"
                : "SELECT id FROM core.reservation ORDER BY created_at DESC LIMIT :lim";
        var spec = jdbc.sql(sql).param("lim", Math.min(limit, 100));
        if (propertyId != null) spec = spec.param("pid", propertyId);
        return spec.query(UUID.class).list().stream().map(this::getReservation).toList();
    }

    public ReservationView getReservation(UUID id) {
        var header = jdbc.sql("""
                SELECT id, confirmation_code, property_id, source, channel_id, guest_ref, status,
                       version, total_minor, currency, created_at, updated_at
                FROM core.reservation WHERE id = :id
                """)
                .param("id", id)
                .query((rs, i) -> new ReservationView(
                        rs.getObject("id", UUID.class),
                        rs.getString("confirmation_code"),
                        rs.getObject("property_id", UUID.class),
                        rs.getString("source"),
                        rs.getObject("channel_id", UUID.class),
                        rs.getString("guest_ref"),
                        rs.getString("status"),
                        rs.getLong("version"),
                        rs.getLong("total_minor"),
                        rs.getString("currency").trim(),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant(),
                        List.of()))
                .optional()
                .orElseThrow(() -> NexusException.notFound("RESERVATION_NOT_FOUND", "Reservation not found: " + id));

        List<LineView> lines = jdbc.sql("""
                SELECT room_type_id, rate_plan_id, stay_date, qty, unit_price_minor, currency
                FROM core.reservation_line WHERE reservation_id = :id ORDER BY room_type_id, stay_date
                """)
                .param("id", id)
                .query((rs, i) -> new LineView(
                        rs.getObject("room_type_id", UUID.class),
                        rs.getObject("rate_plan_id", UUID.class),
                        rs.getDate("stay_date").toLocalDate(),
                        rs.getInt("qty"),
                        rs.getLong("unit_price_minor"),
                        rs.getString("currency").trim()))
                .list();

        return new ReservationView(header.id(), header.confirmationCode(), header.propertyId(), header.source(),
                header.channelId(), header.guestRef(), header.status(), header.version(), header.totalMinor(),
                header.currency(), header.createdAt(), header.updatedAt(), lines);
    }

    public List<IncidentView> listIncidents(String status) {
        String sql = (status != null && !status.isBlank())
                ? "SELECT * FROM core.oversell_incident WHERE status = :status ORDER BY created_at DESC LIMIT 100"
                : "SELECT * FROM core.oversell_incident ORDER BY created_at DESC LIMIT 100";
        var spec = jdbc.sql(sql);
        if (status != null && !status.isBlank()) spec = spec.param("status", status);
        return spec.query((rs, i) -> new IncidentView(
                rs.getObject("id", UUID.class),
                rs.getObject("reservation_id", UUID.class),
                rs.getObject("channel_id", UUID.class),
                rs.getObject("room_type_id", UUID.class),
                rs.getDate("stay_date") != null ? rs.getDate("stay_date").toLocalDate() : null,
                rs.getString("incident_type"),
                rs.getInt("deficit_qty"),
                rs.getString("status"),
                rs.getString("resolution_type"),
                rs.getString("resolution_note"),
                rs.getString("resolved_by"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("resolved_at") != null ? rs.getTimestamp("resolved_at").toInstant() : null
        )).list();
    }

    @Transactional
    public IncidentView resolveIncident(UUID incidentId, String resolutionType, String note, String actor) {
        int updated = jdbc.sql("""
                UPDATE core.oversell_incident
                SET status = 'RESOLVED', resolution_type = :rtype, resolution_note = :note,
                    resolved_by = :actor, resolved_at = :now
                WHERE id = :id AND status IN ('OPEN', 'ACKNOWLEDGED')
                """)
                .param("rtype", resolutionType)
                .param("note", note)
                .param("actor", actor)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", incidentId)
                .update();
        if (updated == 0) {
            throw NexusException.conflict("INCIDENT_ALREADY_RESOLVED", "Incident not found or already resolved.");
        }
        return listIncidents(null).stream().filter(i -> i.id().equals(incidentId)).findFirst().orElseThrow();
    }

    private ReservationView lockReservation(UUID id) {
        jdbc.sql("SELECT id FROM core.reservation WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> NexusException.notFound("RESERVATION_NOT_FOUND", "Reservation not found: " + id));
        return getReservation(id);
    }

    private void insertLines(UUID reservationId, List<LineInput> lines, String defaultCurrency) {
        for (LineInput l : lines) {
            jdbc.sql("""
                    INSERT INTO core.reservation_line (id, reservation_id, room_type_id, rate_plan_id, stay_date, qty, unit_price_minor, currency)
                    VALUES (:id, :rid, :rt, :rp, :d, :qty, :price, :cur)
                    """)
                    .param("id", UUID.randomUUID())
                    .param("rid", reservationId)
                    .param("rt", l.roomTypeId())
                    .param("rp", l.ratePlanId())
                    .param("d", Date.valueOf(l.stayDate()))
                    .param("qty", l.qty())
                    .param("price", l.unitPriceMinor())
                    .param("cur", l.currency() != null ? l.currency() : defaultCurrency)
                    .update();
        }
    }

    private void appendAuditEvent(UUID reservationId, String kind, String actor, Map<String, Object> details) {
        try {
            jdbc.sql("""
                    INSERT INTO core.reservation_event (id, reservation_id, event_kind, actor, details)
                    VALUES (:id, :rid, :kind, :actor, CAST(:details AS jsonb))
                    """)
                    .param("id", UUID.randomUUID())
                    .param("rid", reservationId)
                    .param("kind", kind)
                    .param("actor", actor)
                    .param("details", mapper.writeValueAsString(details))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize reservation audit details", e);
        }
    }

    /**
     * Pure helper for computing net delta per (roomTypeId, stayDate) on reservation modification.
     */
    public static Map<InventoryService.NightKey, Integer> computeNetDeltas(List<LineView> oldLines, List<LineInput> newLines) {
        Map<InventoryService.NightKey, Integer> deltas = new HashMap<>();
        for (LineView old : oldLines) {
            deltas.merge(new InventoryService.NightKey(old.roomTypeId(), old.stayDate()), -old.qty(), Integer::sum);
        }
        for (LineInput n : newLines) {
            deltas.merge(new InventoryService.NightKey(n.roomTypeId(), n.stayDate()), n.qty(), Integer::sum);
        }
        return deltas;
    }

    private static String generateConfirmationCode() {
        StringBuilder sb = new StringBuilder("NX-");
        for (int i = 0; i < 8; i++) {
            sb.append(CODE_ALPHABET.charAt(RNG.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }
}
