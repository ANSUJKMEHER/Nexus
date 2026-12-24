package com.nexus.distribution;

import com.nexus.distribution.sync.ChannelSyncDispatcher;
import com.nexus.distribution.sync.InventoryEventConsumer;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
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
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL 17 + Loopback HTTP + Resilience4j integration proof:
 * 1. Channel B outage opens its CircuitBreaker without blocking Channel A.
 * 2. Non-retryable 400 Bad Request on Channel C goes straight to DLQ (no wasted retries).
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.task.scheduling.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class ChannelSyncDispatcherIT {

    private static HttpServer server;
    private static int port;
    private static final AtomicInteger channelACalls = new AtomicInteger();
    private static final AtomicInteger channelBCalls = new AtomicInteger();
    private static final AtomicInteger channelCCalls = new AtomicInteger();

    static {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/sim/channel-a/", ex -> {
                channelACalls.incrementAndGet();
                byte[] ok = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
                ex.close();
            });
            server.createContext("/sim/channel-b/", ex -> {
                channelBCalls.incrementAndGet();
                byte[] err = "{\"error\":\"outage\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
            });
            server.createContext("/sim/channel-c/", ex -> {
                channelCCalls.incrementAndGet();
                byte[] err = "{\"error\":\"bad contract\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(400, err.length);
                ex.getResponseBody().write(err);
                ex.close();
            });
            server.start();
            port = server.getAddress().getPort();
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
        registry.add("nexus.simulator-base-url", () -> "http://127.0.0.1:" + port);
    }

    @Autowired InventoryEventConsumer coalescer;
    @Autowired ChannelSyncDispatcher dispatcher;
    @Autowired CircuitBreakerRegistry circuitBreakers;
    @Autowired JdbcClient jdbc;

    @Test
    void partnerOutageIsIsolatedAnd400RoutesImmediatelyToDlq() throws InterruptedException {
        UUID prop = UUID.randomUUID();
        LocalDate date = LocalDate.now().plusDays(7);

        // Channel A: 1 healthy room -> SYNCED
        UUID roomA = UUID.randomUUID();
        coalescer.upsertDesiredState("CHANNEL_A", prop, roomA, date, 5L, 4, 1, false);

        // Channel B: 6 failing rooms -> 503 outage trips CircuitBreaker OPEN
        for (int i = 0; i < 6; i++) {
            coalescer.upsertDesiredState("CHANNEL_B", prop, UUID.randomUUID(), date, 1L, 3, 1, false);
        }

        // Channel C: 1 malformed contract room -> 400 routes IMMEDIATELY to DLQ (attempt_count=1!)
        UUID roomC = UUID.randomUUID();
        coalescer.upsertDesiredState("CHANNEL_C", prop, roomC, date, 2L, 8, 1, false);

        dispatcher.dispatchAllChannels();
        // Wait briefly for virtual-thread channel tasks to complete
        long deadline = System.currentTimeMillis() + 8_000;
        while (System.currentTimeMillis() < deadline) {
            int done = jdbc.sql("""
                    SELECT COUNT(*) FROM distribution.channel_sync_state
                    WHERE (channel_code = 'CHANNEL_A' AND room_type_id = :ra AND sync_status = 'SYNCED')
                       OR (channel_code = 'CHANNEL_C' AND room_type_id = :rc AND sync_status = 'DEAD')
                    """)
                    .param("ra", roomA).param("rc", roomC).query(Integer.class).single();
            if (done == 2 && circuitBreakers.circuitBreaker("CHANNEL_B").getState() == CircuitBreaker.State.OPEN) {
                break;
            }
            Thread.sleep(100);
        }

        String statusA = jdbc.sql("""
                SELECT sync_status FROM distribution.channel_sync_state
                WHERE channel_code = 'CHANNEL_A' AND room_type_id = :rt AND stay_date = :d
                """).param("rt", roomA).param("d", Date.valueOf(date)).query(String.class).single();
        assertEquals("SYNCED", statusA, "Channel A must remain unaffected by Channel B/C failures");

        assertEquals(CircuitBreaker.State.OPEN, circuitBreakers.circuitBreaker("CHANNEL_B").getState(),
                "Repeated 503 responses must trip Channel B circuit breaker OPEN");

        Integer dlqCountC = jdbc.sql("""
                SELECT COUNT(*) FROM distribution.dead_letter_item
                WHERE channel_code = 'CHANNEL_C' AND room_type_id = :rt AND reason_code = 'NON_RETRYABLE'
                """).param("rt", roomC).query(Integer.class).single();
        assertEquals(1, dlqCountC, "400 Bad Request must route directly to DLQ without retry storms");
        assertEquals(1, channelCCalls.get(), "Non-retryable 400 must only be attempted once");
    }
}
