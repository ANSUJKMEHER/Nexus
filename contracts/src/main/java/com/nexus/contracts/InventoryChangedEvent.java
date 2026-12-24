package com.nexus.contracts;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Immutable event emitted whenever authoritative ARI state changes for a (roomTypeId, stayDate).
 * Version increases strictly monotonically per (roomTypeId, stayDate).
 */
public record InventoryChangedEvent(
        UUID propertyId,
        UUID roomTypeId,
        LocalDate stayDate,
        long version,
        int availableQty,
        int physicalNetQty,
        int totalSellable,
        int overbookingLimit,
        int minLos,
        boolean stopSell,
        String reason
) {
    public String partitionKey() {
        return roomTypeId + ":" + stayDate;
    }
}
