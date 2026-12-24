package com.nexus.core.common;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/v1/ops")
public class OpsSummaryController {
    private final JdbcClient jdbc;

    public OpsSummaryController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record CoreSummary(
            long confirmedReservations,
            long cancelledReservations,
            long openIncidents,
            long pendingOutboxEvents,
            long pendingInboundMessages,
            long quarantinedInboundMessages,
            long activeHolds,
            Instant capturedAt
    ) {}

    public record InboundMessageView(
            String id, String channelCode, String externalEventId, String externalReservationId,
            long externalRevision, String eventType, String status, String errorReason, Instant receivedAt
    ) {}

    @GetMapping("/summary")
    public CoreSummary summary() {
        return new CoreSummary(
                count("SELECT COUNT(*) FROM core.reservation WHERE status = 'CONFIRMED'"),
                count("SELECT COUNT(*) FROM core.reservation WHERE status = 'CANCELLED'"),
                count("SELECT COUNT(*) FROM core.oversell_incident WHERE status IN ('OPEN', 'ACKNOWLEDGED')"),
                count("SELECT COUNT(*) FROM core.outbox_event WHERE status = 'PENDING'"),
                count("SELECT COUNT(*) FROM core.inbound_message WHERE status = 'PENDING'"),
                count("SELECT COUNT(*) FROM core.inbound_message WHERE status = 'QUARANTINED'"),
                count("SELECT COUNT(*) FROM core.inventory_hold WHERE status = 'ACTIVE'"),
                Instant.now()
        );
    }

    @GetMapping("/inbound-messages")
    public List<InboundMessageView> listInbound() {
        return jdbc.sql("""
                SELECT m.id::text, c.code AS channel_code, m.external_event_id, m.external_reservation_id,
                       m.external_revision, m.event_type, m.status, m.error_reason, m.received_at
                FROM core.inbound_message m
                JOIN core.channel c ON c.id = m.channel_id
                ORDER BY m.received_at DESC
                LIMIT 50
                """)
                .query((rs, i) -> new InboundMessageView(
                        rs.getString("id"),
                        rs.getString("channel_code"),
                        rs.getString("external_event_id"),
                        rs.getString("external_reservation_id"),
                        rs.getLong("external_revision"),
                        rs.getString("event_type"),
                        rs.getString("status"),
                        rs.getString("error_reason"),
                        rs.getTimestamp("received_at").toInstant()))
                .list();
    }

    private long count(String sql) {
        Long value = jdbc.sql(sql).query(Long.class).single();
        return value != null ? value : 0L;
    }
}
