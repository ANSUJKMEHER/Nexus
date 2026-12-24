package com.nexus.simulator;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SimulatorStoreTest {

    @Test
    void versionedChannelRejectsStaleUpdatesAndBlindChannelOverwrites() {
        SimulatorStore store = new SimulatorStore();
        UUID room = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 12, 25);

        assertTrue(store.putVersioned("CHANNEL_A", room, date, 5, false, 10));
        assertFalse(store.putVersioned("CHANNEL_A", room, date, 99, false, 7));
        assertEquals(5, store.getState("CHANNEL_A", room, date).available());
        assertEquals(10L, store.getState("CHANNEL_A", room, date).version());

        // Legacy Channel B intentionally accepts blind overwrites (demonstrating why single-flight + reconciliation matter!)
        store.putBlind("CHANNEL_B", room, date, 4, false);
        store.putBlind("CHANNEL_B", room, date, 99, false);
        assertEquals(99, store.getState("CHANNEL_B", room, date).available());
        assertNull(store.getState("CHANNEL_B", room, date).version());
    }
}
