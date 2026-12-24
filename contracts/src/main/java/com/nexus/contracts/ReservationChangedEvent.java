package com.nexus.contracts;

import java.util.UUID;

/**
 * PII-free reservation lifecycle event for audit, read models, and ops dashboards.
 */
public record ReservationChangedEvent(
        UUID reservationId,
        UUID propertyId,
        String source,
        String channelCode,
        String status,
        long version,
        String eventKind
) {}
