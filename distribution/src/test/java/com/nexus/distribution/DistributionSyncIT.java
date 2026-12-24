package com.nexus.distribution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.contracts.EventEnvelope;
import com.nexus.contracts.InventoryChangedEvent;
import com.nexus.distribution.reconciliation.ReconciliationService;
import com.nexus.distribution.sync.InventoryEventConsumer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Real PostgreSQL 17 Testcontainers proof for Distribution Worker:
 * 1. Burst coalescing, monotonic version fencing, and processed_event deduplication.
 * 2. Advisory-locked reconciliation drift repair + stale snapshot fencing (SKIPPED_STALE).
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.task.scheduling.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class DistributionSyncIT {

    private static final UUID SNAP_PROP = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SNAP_ROOM_REPAIR = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000010");
    private static final UUID SNAP_ROOM_STALE = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000020");
    private static final LocalDate SNAP_DATE = LocalDate.now().plusDays(2);
    private static HttpServer mockServer;
    private static int mockPort;

    static {
        try {
            mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/internal/v1/inventory-snapshot", exchange -> {
                String body = """
                        [
                          {"propertyId":"%s","roomTypeId":"%s","stayDate":"%s","availableQty":4,"minLos":1,"stopSell":false,"version":20},
                          {"propertyId":"%s","roomTypeId":"%s","stayDate":"%s","availableQty":8,"minLos":1,"stopSell":false,"version":20}
                        ]
                        """.formatted(SNAP_PROP, SNAP_ROOM_REPAIR, SNAP_DATE, SNAP_PROP, SNAP_ROOM_STALE, SNAP_DATE);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            mockServer.createContext("/sim/state/", exchange -> {
                // Simulate drifted remote availability=99 on both rooms
                byte[] bytes = "{\"available\":99,\"stopSell\":false,\"version\":1}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            mockServer.start();
            mockPort = mockServer.getAddress().getPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("nexus")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=distribution");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("nexus.core-base-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("nexus.simulator-base-url", () -> "http://127.0.0.1:" + mockPort);
    }

    @Autowired InventoryEventConsumer consumer;
    @Autowired ReconciliationService reconciliation;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcClient jdbc;

    @Test
    void coalescesBurstAndIgnoresStaleAndDuplicateEvents() throws Exception {
        UUID prop = UUID.randomUUID();
        UUID room = UUID.randomUUID();
        LocalDate date = LocalDate.now().plusDays(12);

        UUID dupEventId = UUID.randomUUID();
        String msgV12 = mapper.writeValueAsString(new EventEnvelope<>(
                dupEventId, "inventory.changed.v1", 1, Instant.now(),
                room + ":" + date, Map.of(),
                new InventoryChangedEvent(prop, room, date, 12L, 3, 3, 10, 0, 1, false, "DIRECT_BOOKING")));

        consumer.onInventoryChanged(msgV12);
        consumer.onInventoryChanged(msgV12);

        String msgStaleV9 = mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), "inventory.changed.v1", 1, Instant.now(),
                room + ":" + date, Map.of(),
                new InventoryChangedEvent(prop, room, date, 9L, 99, 99, 10, 0, 1, false, "LATE_OUTBOX")));
        consumer.onInventoryChanged(msgStaleV9);

        String msgV50 = mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), "inventory.changed.v1", 1, Instant.now(),
                room + ":" + date, Map.of(),
                new InventoryChangedEvent(prop, room, date, 50L, 1, 1, 10, 0, 1, false, "FLASH_SALE")));
        consumer.onInventoryChanged(msgV50);

        Integer rowCount = jdbc.sql("""
                SELECT COUNT(*) FROM distribution.channel_sync_state
                WHERE room_type_id = :rt AND stay_date = :d
                """).param("rt", room).param("d", Date.valueOf(date)).query(Integer.class).single();
        assertEquals(3, rowCount);

        Long desiredVersion = jdbc.sql("""
                SELECT desired_version FROM distribution.channel_sync_state
                WHERE channel_code = 'CHANNEL_A' AND room_type_id = :rt AND stay_date = :d
                """).param("rt", room).param("d", Date.valueOf(date)).query(Long.class).single();
        assertEquals(50L, desiredVersion);

        Integer dedupCount = jdbc.sql("SELECT COUNT(*) FROM distribution.processed_event WHERE event_id = :eid")
                .param("eid", dupEventId).query(Integer.class).single();
        assertEquals(1, dedupCount);
    }

    @Test
    void reconciliationRepairsDriftAndFencesAgainstStaleSnapshotOverwrite() {
        // Pre-seed SNAP_ROOM_STALE at newer desired_version=25 (live update already ahead of snapshot v20!)
        consumer.upsertDesiredState("CHANNEL_B", SNAP_PROP, SNAP_ROOM_STALE, SNAP_DATE, 25L, 2, 1, false);

        var run = reconciliation.runForChannel("CHANNEL_B");
        assertEquals("COMPLETED", run.status());
        assertEquals(2, run.checkedCount());
        assertEquals(2, run.driftCount());
        assertEquals(1, run.repairedCount());

        // Repair room must be queued at v20, available=4
        Long repairedVer = jdbc.sql("""
                SELECT desired_version FROM distribution.channel_sync_state
                WHERE channel_code = 'CHANNEL_B' AND room_type_id = :rt AND stay_date = :d
                """).param("rt", SNAP_ROOM_REPAIR).param("d", Date.valueOf(SNAP_DATE)).query(Long.class).single();
        assertEquals(20L, repairedVer);

        // Newer live room MUST stay fenced at v25 (never rolled back to v20!)
        Long fencedVer = jdbc.sql("""
                SELECT desired_version FROM distribution.channel_sync_state
                WHERE channel_code = 'CHANNEL_B' AND room_type_id = :rt AND stay_date = :d
                """).param("rt", SNAP_ROOM_STALE).param("d", Date.valueOf(SNAP_DATE)).query(Long.class).single();
        assertEquals(25L, fencedVer);

        String staleAction = jdbc.sql("""
                SELECT action FROM distribution.reconciliation_discrepancy
                WHERE run_id = :runId AND room_type_id = :rt
                """).param("runId", run.id()).param("rt", SNAP_ROOM_STALE).query(String.class).single();
        assertEquals("SKIPPED_STALE", staleAction);
    }
}
