package com.nexus.core.inventory;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Pure domain arithmetic for nightly ARI availability.
 * Notice: physicalNetQty can be negative when an OTA booking is force-accepted (oversell!).
 */
public record InventoryDayRow(
        UUID id,
        UUID propertyId,
        UUID roomTypeId,
        String roomTypeCode,
        LocalDate stayDate,
        int totalSellable,
        int confirmedDirect,
        int confirmedChannel,
        int heldQty,
        int overbookingLimit,
        int minLos,
        boolean stopSell,
        long version
) {
    public int physicalNetQty() {
        return totalSellable - confirmedDirect - confirmedChannel;
    }

    public int availableQty() {
        return totalSellable + overbookingLimit - confirmedDirect - confirmedChannel - heldQty;
    }
}
