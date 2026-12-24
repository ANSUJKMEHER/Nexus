package com.nexus.core;

import com.nexus.core.common.NexusException;
import com.nexus.core.reservation.ReservationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Real PostgreSQL Testcontainers concurrency proof (runs automatically when Docker is available, e.g. GitHub Actions CI).
 * Verifies: 50 concurrent threads targeting 10 available rooms NEVER oversell.
 */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class BookingConcurrencyIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("nexus")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=core");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("nexus.outbox.enabled", () -> "false");
    }

    @Autowired
    ReservationService reservationService;

    @Autowired
    JdbcClient jdbc;

    @Test
    void fiftyConcurrentRequestsForTenRoomsCreateExactlyTenDirectReservations() throws InterruptedException {
        UUID propertyId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID roomTypeId = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
        LocalDate stayDate = LocalDate.now().plusDays(10);

        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        reservationService.createDirectReservation(
                                new ReservationService.CreateDirectCommand(
                                        propertyId, null, "GUEST-" + idx, "INR",
                                        List.of(new ReservationService.LineInput(roomTypeId, null, stayDate, 1, 850000, "INR"))),
                                "idem-conc-" + idx);
                        succeeded.incrementAndGet();
                    } catch (NexusException ex) {
                        if (ex.getCode().equals("INSUFFICIENT_INVENTORY")) {
                            conflicts.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await();
        }

        assertEquals(10, succeeded.get(), "Exactly 10 rooms should be booked");
        assertEquals(40, conflicts.get(), "Remaining 40 requests must receive INSUFFICIENT_INVENTORY conflict");

        int confirmedDirect = jdbc.sql("""
                SELECT confirmed_direct FROM core.inventory_day
                WHERE room_type_id = :rt AND stay_date = :d
                """)
                .param("rt", roomTypeId)
                .param("d", java.sql.Date.valueOf(stayDate))
                .query(Integer.class)
                .single();
        assertEquals(10, confirmedDirect);
    }
}
