package com.nexus.core.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.contracts.EventEnvelope;
import com.nexus.contracts.InventoryChangedEvent;
import com.nexus.contracts.RateChangedEvent;
import com.nexus.contracts.ReservationChangedEvent;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Writes domain events into core.outbox_event inside the caller's PostgreSQL transaction.
 * Captures W3C traceparent header so distributed traces survive the outbox boundary.
 */
@Service
public class OutboxWriter {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Tracer tracer;
    private final Clock clock;

    public OutboxWriter(JdbcClient jdbc, ObjectMapper mapper, Tracer tracer, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tracer = tracer;
        this.clock = clock;
    }

    public void enqueueInventoryChanged(InventoryChangedEvent event) {
        EventEnvelope<InventoryChangedEvent> envelope = new EventEnvelope<>(
                UUID.randomUUID(),
                "inventory.changed.v1",
                1,
                Instant.now(clock),
                event.partitionKey(),
                currentTraceHeaders(),
                event
        );
        insert("INVENTORY_DAY", event.partitionKey(), EventEnvelope.TOPIC_INVENTORY_CHANGED,
                "inventory.changed.v1", event.partitionKey(), envelope);
    }

    public void enqueueRateChanged(RateChangedEvent event) {
        EventEnvelope<RateChangedEvent> envelope = new EventEnvelope<>(
                UUID.randomUUID(),
                "rate.changed.v1",
                1,
                Instant.now(clock),
                event.partitionKey(),
                currentTraceHeaders(),
                event
        );
        insert("RATE_DAY", event.partitionKey(), EventEnvelope.TOPIC_RATE_CHANGED,
                "rate.changed.v1", event.partitionKey(), envelope);
    }

    public void enqueueReservationChanged(ReservationChangedEvent event) {
        EventEnvelope<ReservationChangedEvent> envelope = new EventEnvelope<>(
                UUID.randomUUID(),
                "reservation.changed.v1",
                1,
                Instant.now(clock),
                event.reservationId().toString(),
                currentTraceHeaders(),
                event
        );
        insert("RESERVATION", event.reservationId().toString(), EventEnvelope.TOPIC_RESERVATION_CHANGED,
                "reservation.changed.v1", event.reservationId().toString(), envelope);
    }

    private void insert(String aggregateType, String aggregateId, String topic, String eventType,
                        String partitionKey, EventEnvelope<?> envelope) {
        try {
            jdbc.sql("""
                    INSERT INTO core.outbox_event (id, aggregate_type, aggregate_id, event_type, topic, partition_key, headers, payload, status)
                    VALUES (:id, :aggType, :aggId, :evType, :topic, :pkey, CAST(:headers AS jsonb), CAST(:payload AS jsonb), 'PENDING')
                    """)
                    .param("id", envelope.eventId())
                    .param("aggType", aggregateType)
                    .param("aggId", aggregateId)
                    .param("evType", eventType)
                    .param("topic", topic)
                    .param("pkey", partitionKey)
                    .param("headers", mapper.writeValueAsString(envelope.headers()))
                    .param("payload", mapper.writeValueAsString(envelope))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox event", e);
        }
    }

    private Map<String, String> currentTraceHeaders() {
        Map<String, String> headers = new HashMap<>();
        Span span = tracer.currentSpan();
        if (span != null) {
            String traceId = span.context().traceId();
            String spanId = span.context().spanId();
            boolean sampled = Boolean.TRUE.equals(span.context().sampled());
            headers.put(EventEnvelope.TRACEPARENT_HEADER, "00-" + traceId + "-" + spanId + "-" + (sampled ? "01" : "00"));
        }
        return headers;
    }
}
