package com.nexus.contracts;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Immutable event emitted whenever a nightly rate plan price changes.
 * Uses integer minor units (e.g., paise/cents) to avoid floating-point rounding drift.
 */
public record RateChangedEvent(
        UUID propertyId,
        UUID roomTypeId,
        UUID ratePlanId,
        LocalDate stayDate,
        long priceMinor,
        String currency,
        String reason
) {
    public String partitionKey() {
        return roomTypeId + ":" + ratePlanId + ":" + stayDate;
    }
}
