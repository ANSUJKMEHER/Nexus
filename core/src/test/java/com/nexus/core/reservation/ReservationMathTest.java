package com.nexus.core.reservation;

import com.nexus.core.inventory.InventoryDayRow;
import com.nexus.core.inventory.InventoryService;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ReservationMathTest {

    @Test
    void netDeltaComputesCorrectAddKeepReleaseForDateShift() {
        UUID rt = UUID.randomUUID();
        LocalDate d1 = LocalDate.of(2026, 12, 25);
        LocalDate d2 = LocalDate.of(2026, 12, 26);
        LocalDate d3 = LocalDate.of(2026, 12, 27);

        var oldLines = List.of(
                new ReservationService.LineView(rt, null, d1, 2, 10000, "USD"),
                new ReservationService.LineView(rt, null, d2, 2, 10000, "USD")
        );
        var newLines = List.of(
                new ReservationService.LineInput(rt, null, d2, 1, 10000, "USD"),
                new ReservationService.LineInput(rt, null, d3, 3, 10000, "USD")
        );

        var deltas = ReservationService.computeNetDeltas(oldLines, newLines);
        assertEquals(-2, deltas.get(new InventoryService.NightKey(rt, d1)));
        assertEquals(-1, deltas.get(new InventoryService.NightKey(rt, d2)));
        assertEquals(3, deltas.get(new InventoryService.NightKey(rt, d3)));
    }

    @Test
    void inventoryAvailabilityReflectsOversellAndOverbookingLimit() {
        InventoryDayRow normal = new InventoryDayRow(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "DLX",
                LocalDate.now(), 10, 4, 3, 1, 2, 1, false, 1);
        assertEquals(3, normal.physicalNetQty());
        assertEquals(4, normal.availableQty());

        InventoryDayRow oversold = new InventoryDayRow(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "DLX",
                LocalDate.now(), 5, 3, 4, 0, 0, 1, true, 9);
        assertEquals(-2, oversold.physicalNetQty());
        assertEquals(-2, oversold.availableQty());
    }

    @Test
    void demandSortingPreventsDeadlockOrdering() {
        UUID rtA = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID rtB = UUID.fromString("00000000-0000-0000-0000-000000000002");
        LocalDate d1 = LocalDate.of(2026, 12, 25);
        LocalDate d2 = LocalDate.of(2026, 12, 26);

        var sorted = InventoryService.sortDemands(List.of(
                new InventoryService.NightDemand(rtB, d2, 1),
                new InventoryService.NightDemand(rtA, d2, 1),
                new InventoryService.NightDemand(rtA, d1, 1)
        ));
        assertEquals(rtA, sorted.get(0).roomTypeId());
        assertEquals(d1, sorted.get(0).stayDate());
        assertEquals(d2, sorted.get(1).stayDate());
        assertEquals(rtB, sorted.get(2).roomTypeId());
    }
}
