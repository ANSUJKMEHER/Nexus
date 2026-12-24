package com.nexus.distribution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.contracts.EventEnvelope;
import com.nexus.contracts.InventoryChangedEvent;
import com.nexus.distribution.sync.InventoryEventConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Real PostgreSQL 17 Testcontainers proof for Distribution Worker coalescing,
 * monotonic version fencing, and processed_event deduplication.
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.task.scheduling.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class DistributionSyncIT {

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
    }

    @Autowired InventoryEventConsumer consumer;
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

        // Deliver v=12 twice (duplicate eventId)
        consumer.onInventoryChanged(msgV12);
        consumer.onInventoryChanged(msgV12);

        // Deliver stale v=9 with a NEW eventId — version fence MUST ignore it!
        String msgStaleV9 = mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), "inventory.changed.v1", 1, Instant.now(),
                room + ":" + date, Map.of(),
                new InventoryChangedEvent(prop, room, date, 9L, 99, 99, 10, 0, 1, false, "LATE_OUTBOX")));
        consumer.onInventoryChanged(msgStaleV9);

        // Deliver newer v=50 — must coalesce into the same single row per channel
        String msgV50 = mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), "inventory.changed.v1", 1, Instant.now(),
                room + ":" + date, Map.of(),
                new InventoryChangedEvent(prop, room, date, 50L, 1, 1, 10, 0, 1, false, "FLASH_SALE")));
        consumer.onInventoryChanged(msgV50);

        Integer rowCount = jdbc.sql("""
                SELECT COUNT(*) FROM distribution.channel_sync_state
                WHERE room_type_id = :rt AND stay_date = :d
                """)
                .param("rt", room).param("d", Date.valueOf(date))
                .query(Integer.class).single();
        assertEquals(3, rowCount, "Exactly 1 coalesced row per channel (A, B, C)");

        Long desiredVersion = jdbc.sql("""
                SELECT desired_version FROM distribution.channel_sync_state
                WHERE channel_code = 'CHANNEL_A' AND room_type_id = :rt AND stay_date = :d
                """)
                .param("rt", room).param("d", Date.valueOf(date))
                .query(Long.class).single();
        assertEquals(50L, desiredVersion);

        Integer desiredAvail = jdbc.sql("""
                SELECT desired_available FROM distribution.channel_sync_state
                WHERE channel_code = 'CHANNEL_A' AND room_type_id = :rt AND stay_date = :d
                """)
                .param("rt", room).param("d", Date.valueOf(date))
                .query(Integer.class).single();
        assertEquals(1, desiredAvail);

        Integer dedupCount = jdbc.sql("SELECT COUNT(*) FROM distribution.processed_event WHERE event_id = :eid")
                .param("eid", dupEventId).query(Integer.class).single();
        assertEquals(1, dedupCount);
    }
}
