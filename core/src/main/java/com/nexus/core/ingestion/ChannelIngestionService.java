package com.nexus.core.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.core.common.IdempotencyService;
import com.nexus.core.common.NexusException;
import com.nexus.core.reservation.ReservationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Service
public class ChannelIngestionService {
    private static final Logger log = LoggerFactory.getLogger(ChannelIngestionService.class);

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final ReservationService reservationService;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ChannelIngestionService(JdbcClient jdbc,
                                   ObjectMapper mapper,
                                   ReservationService reservationService,
                                   TransactionTemplate tx,
                                   Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.reservationService = reservationService;
        this.tx = tx;
        this.clock = clock;
    }

    public record InboundAck(UUID messageId, String status, boolean duplicate) {}

    /**
     * Durably stores signed webhook into core.inbound_message and returns immediately (202 Accepted).
     */
    @Transactional
    public InboundAck enqueueWebhook(String channelCode, String rawBody) {
        UUID channelId = jdbc.sql("SELECT id FROM core.channel WHERE code = :code")
                .param("code", channelCode)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> NexusException.notFound("CHANNEL_NOT_FOUND", "Unknown channel: " + channelCode));

        JsonNode root;
        try {
            root = mapper.readTree(rawBody);
        } catch (Exception e) {
            throw NexusException.unprocessable("INVALID_JSON", "Malformed JSON webhook body");
        }
        String externalEventId = requiredText(root, "externalEventId");
        String externalResId = requiredText(root, "externalReservationId");
        long revision = root.path("externalRevision").asLong(0);
        String eventType = requiredText(root, "eventType").toUpperCase();
        if (revision < 1 || !List.of("CREATE", "MODIFY", "CANCEL").contains(eventType)) {
            throw NexusException.unprocessable("INVALID_EVENT", "externalRevision >= 1 and valid eventType required");
        }

        String hash = IdempotencyService.sha256(rawBody);
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO core.inbound_message
                    (id, channel_id, external_event_id, external_reservation_id, external_revision, event_type, payload_hash, raw_payload, status)
                VALUES (:id, :cid, :eid, :erid, :rev, :etype, :hash, CAST(:raw AS jsonb), 'PENDING')
                ON CONFLICT (channel_id, external_event_id) DO NOTHING
                """)
                .param("id", id)
                .param("cid", channelId)
                .param("eid", externalEventId)
                .param("erid", externalResId)
                .param("rev", revision)
                .param("etype", eventType)
                .param("hash", hash)
                .param("raw", rawBody)
                .update();

        if (inserted == 0) {
            UUID existingId = jdbc.sql("""
                    SELECT id FROM core.inbound_message WHERE channel_id = :cid AND external_event_id = :eid
                    """)
                    .param("cid", channelId)
                    .param("eid", externalEventId)
                    .query(UUID.class)
                    .single();
            return new InboundAck(existingId, "DUPLICATE_IGNORED", true);
        }
        return new InboundAck(id, "ACCEPTED", false);
    }

    @Scheduled(fixedDelayString = "${nexus.ingestion.processor-interval-ms:500}")
    public void processPendingMessages() {
        List<UUID> ids = jdbc.sql("""
                SELECT id FROM core.inbound_message
                WHERE status = 'PENDING'
                ORDER BY received_at
                LIMIT 25
                """)
                .query(UUID.class)
                .list();
        for (UUID id : ids) {
            try {
                tx.executeWithoutResult(status -> processOne(id));
            } catch (Exception ex) {
                log.error("Quarantining inbound_message {} due to error: {}", id, ex.getMessage());
                jdbc.sql("""
                        UPDATE core.inbound_message
                        SET status = 'QUARANTINED', error_reason = :err, processed_at = :now
                        WHERE id = :id AND status = 'PENDING'
                        """)
                        .param("err", ex.getMessage())
                        .param("now", Timestamp.from(clock.instant()))
                        .param("id", id)
                        .update();
            }
        }
    }

    private void processOne(UUID messageId) {
        var msg = jdbc.sql("""
                SELECT m.id, m.channel_id, c.code AS channel_code, m.external_reservation_id,
                       m.external_revision, m.event_type, m.payload_hash, m.raw_payload::text AS payload_text
                FROM core.inbound_message m
                JOIN core.channel c ON c.id = m.channel_id
                WHERE m.id = :id AND m.status = 'PENDING'
                FOR UPDATE SKIP LOCKED
                """)
                .param("id", messageId)
                .query((rs, i) -> new PendingMsg(
                        rs.getObject("id", UUID.class),
                        rs.getObject("channel_id", UUID.class),
                        rs.getString("channel_code"),
                        rs.getString("external_reservation_id"),
                        rs.getLong("external_revision"),
                        rs.getString("event_type"),
                        rs.getString("payload_hash"),
                        rs.getString("payload_text")))
                .optional();

        if (msg.isEmpty()) return;
        PendingMsg m = msg.get();

        // Lock channel_reservation row (if present) to serialize out-of-order events for the same booking
        var existingOpt = jdbc.sql("""
                SELECT id, reservation_id, highest_revision, status, last_payload_hash
                FROM core.channel_reservation
                WHERE channel_id = :cid AND external_reservation_id = :erid
                FOR UPDATE
                """)
                .param("cid", m.channelId())
                .param("erid", m.externalResId())
                .query((rs, i) -> new ChannelResRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("reservation_id", UUID.class),
                        rs.getLong("highest_revision"),
                        rs.getString("status"),
                        rs.getString("last_payload_hash")))
                .optional();

        ChannelRevisionPolicy.ExistingStatus exStatus = existingOpt
                .map(r -> ChannelRevisionPolicy.ExistingStatus.valueOf(r.status()))
                .orElse(ChannelRevisionPolicy.ExistingStatus.NONE);
        long highRev = existingOpt.map(ChannelResRow::highestRevision).orElse(0L);
        String lastHash = existingOpt.map(ChannelResRow::lastPayloadHash).orElse(null);

        var decision = ChannelRevisionPolicy.evaluate(
                exStatus, highRev, lastHash,
                ChannelRevisionPolicy.IncomingType.valueOf(m.eventType()),
                m.externalRevision(), m.payloadHash());

        switch (decision) {
            case IGNORE_STALE, IGNORE_DUPLICATE_SAME_PAYLOAD -> markMessage(m.id(), "STALE_IGNORED", null);
            case FLAG_CONFLICT_SAME_REVISION -> {
                reservationService.recordIncident(
                        existingOpt.map(ChannelResRow::reservationId).orElse(null),
                        m.channelId(), null, null, "PAYLOAD_CONFLICT", 0);
                markMessage(m.id(), "CONFLICT", "Same external revision received with conflicting payload hash");
            }
            case CREATE_CANCEL_TOMBSTONE -> {
                jdbc.sql("""
                        INSERT INTO core.channel_reservation
                            (id, channel_id, external_reservation_id, reservation_id, highest_revision, status, last_payload_hash)
                        VALUES (:id, :cid, :erid, NULL, :rev, 'CANCELLED', :hash)
                        """)
                        .param("id", UUID.randomUUID())
                        .param("cid", m.channelId())
                        .param("erid", m.externalResId())
                        .param("rev", m.externalRevision())
                        .param("hash", m.payloadHash())
                        .update();
                markMessage(m.id(), "PROCESSED", "Created cancel tombstone (no inventory delta applied)");
            }
            case APPLY_CREATE -> {
                ParsedBooking pb = parseBooking(m.channelId(), m.payloadText());
                UUID resId = reservationService.createChannelReservationForceAccept(
                        pb.propertyId(), m.channelId(), m.channelCode(), pb.guestRef(), pb.currency(), pb.lines());
                jdbc.sql("""
                        INSERT INTO core.channel_reservation
                            (id, channel_id, external_reservation_id, reservation_id, highest_revision, status, last_payload_hash)
                        VALUES (:id, :cid, :erid, :rid, :rev, 'ACTIVE', :hash)
                        """)
                        .param("id", UUID.randomUUID())
                        .param("cid", m.channelId())
                        .param("erid", m.externalResId())
                        .param("rid", resId)
                        .param("rev", m.externalRevision())
                        .param("hash", m.payloadHash())
                        .update();
                markMessage(m.id(), "PROCESSED", null);
            }
            case APPLY_MODIFY -> {
                ChannelResRow cr = existingOpt.orElseThrow();
                ParsedBooking pb = parseBooking(m.channelId(), m.payloadText());
                reservationService.modifyChannelReservationForceAccept(
                        cr.reservationId(), m.channelId(), m.channelCode(), pb.lines());
                jdbc.sql("""
                        UPDATE core.channel_reservation
                        SET highest_revision = :rev, last_payload_hash = :hash, updated_at = :now
                        WHERE id = :id
                        """)
                        .param("rev", m.externalRevision())
                        .param("hash", m.payloadHash())
                        .param("now", Timestamp.from(clock.instant()))
                        .param("id", cr.id())
                        .update();
                markMessage(m.id(), "PROCESSED", null);
            }
            case APPLY_CANCEL -> {
                ChannelResRow cr = existingOpt.orElseThrow();
                if (cr.reservationId() != null) {
                    reservationService.cancelReservation(cr.reservationId(), m.channelCode());
                }
                jdbc.sql("""
                        UPDATE core.channel_reservation
                        SET status = 'CANCELLED', highest_revision = :rev, last_payload_hash = :hash, updated_at = :now
                        WHERE id = :id
                        """)
                        .param("rev", m.externalRevision())
                        .param("hash", m.payloadHash())
                        .param("now", Timestamp.from(clock.instant()))
                        .param("id", cr.id())
                        .update();
                markMessage(m.id(), "PROCESSED", null);
            }
        }
    }

    private ParsedBooking parseBooking(UUID channelId, String payloadJson) {
        try {
            JsonNode root = mapper.readTree(payloadJson);
            String extRoomCode = requiredText(root, "externalRoomCode");
            var mapping = jdbc.sql("""
                    SELECT property_id, room_type_id, rate_plan_id
                    FROM core.channel_mapping
                    WHERE channel_id = :cid AND external_room_code = :code
                    """)
                    .param("cid", channelId)
                    .param("code", extRoomCode)
                    .query((rs, i) -> new MappingRow(
                            rs.getObject("property_id", UUID.class),
                            rs.getObject("room_type_id", UUID.class),
                            rs.getObject("rate_plan_id", UUID.class)))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Unmapped external room code: " + extRoomCode));

            LocalDate checkIn = LocalDate.parse(requiredText(root, "checkIn"));
            LocalDate checkOut = LocalDate.parse(requiredText(root, "checkOut"));
            if (!checkOut.isAfter(checkIn)) {
                throw new IllegalArgumentException("checkOut must be after checkIn");
            }
            int qty = root.path("qty").asInt(1);
            long priceMinor = root.path("unitPriceMinor").asLong(0);
            String currency = root.path("currency").asText("USD");
            String guestRef = root.path("guestRef").asText("OTA-GUEST");

            List<ReservationService.LineInput> lines = checkIn.datesUntil(checkOut)
                    .map(d -> new ReservationService.LineInput(mapping.roomTypeId(), mapping.ratePlanId(), d, qty, priceMinor, currency))
                    .toList();
            return new ParsedBooking(mapping.propertyId(), guestRef, currency, lines);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse booking payload: " + e.getMessage(), e);
        }
    }

    private void markMessage(UUID id, String status, String reason) {
        jdbc.sql("""
                UPDATE core.inbound_message
                SET status = :status, error_reason = :reason, processed_at = :now
                WHERE id = :id
                """)
                .param("status", status)
                .param("reason", reason)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", id)
                .update();
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode child = node.path(field);
        if (child.isMissingNode() || child.asText().isBlank()) {
            throw new IllegalArgumentException("Missing required field: " + field);
        }
        return child.asText();
    }

    private record PendingMsg(UUID id, UUID channelId, String channelCode, String externalResId,
                              long externalRevision, String eventType, String payloadHash, String payloadText) {}
    private record ChannelResRow(UUID id, UUID reservationId, long highestRevision, String status, String lastPayloadHash) {}
    private record MappingRow(UUID propertyId, UUID roomTypeId, UUID ratePlanId) {}
    private record ParsedBooking(UUID propertyId, String guestRef, String currency, List<ReservationService.LineInput> lines) {}
}
