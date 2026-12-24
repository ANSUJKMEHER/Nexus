package com.nexus.contracts;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Versioned envelope published across Kafka topics.
 * Carries W3C traceparent inside headers so traces remain continuous across the outbox boundary.
 */
public record EventEnvelope<T>(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        String partitionKey,
        Map<String, String> headers,
        T payload
) {
    public static final String TOPIC_INVENTORY_CHANGED = "nexus.inventory.changed.v1";
    public static final String TOPIC_RATE_CHANGED = "nexus.rate.changed.v1";
    public static final String TOPIC_RESERVATION_CHANGED = "nexus.reservation.changed.v1";
    public static final String TOPIC_INVENTORY_DLT = "nexus.inventory.changed.v1.dlt";
    public static final String TRACEPARENT_HEADER = "traceparent";
}
