package com.nexus.core;

import com.nexus.core.common.NexusException;
import com.nexus.core.ingestion.ChannelIngestionService;
import com.nexus.core.inventory.InventoryService;
import com.nexus.core.inventory.RateController;
import com.nexus.core.outbox.OutboxRetentionJob;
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

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL 17 Testcontainers end-to-end correctness & concurrency proof suite.
 * Runs automatically in CI via maven-failsafe-plugin (`mvn verify`).
 */
@SpringBootTest(properties = {
        "nexus.scheduling.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class BookingConcurrencyIT {

    private static final UUID PROPERTY_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ROOM_DLX = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");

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

    @Autowired ReservationService reservationService;
    @Autowired InventoryService inventoryService;
    @Autowired RateController rateController;
    @Autowired ChannelIngestionService ingestionService;
    @Autowired OutboxRetentionJob retentionJob;
    @Autowired JdbcClient jdbc;

    @Test
    void fiftyConcurrentRequestsForTenRoomsCreateExactlyTenDirectReservations() throws InterruptedException {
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
                                        PROPERTY_ID, null, "GUEST-" + idx, "INR",
                                        List.of(new ReservationService.LineInput(ROOM_DLX, null, stayDate, 1, 850000, "INR"))),
                                "idem-conc-" + idx);
                        succeeded.incrementAndGet();
                    } catch (NexusException ex) {
                        if ("INSUFFICIENT_INVENTORY".equals(ex.getCode())) {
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
        assertEquals(40, conflicts.get(), "Remaining 40 requests must receive INSUFFICIENT_INVENTORY");
        assertEquals(10, queryInt("SELECT confirmed_direct FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, stayDate));
        assertEquals(10, queryInt("SELECT COUNT(*) FROM core.outbox_event WHERE event_type = 'inventory.changed.v1' AND partition_key = :pk",
                ROOM_DLX + ":" + stayDate));
    }

    @Test
    void idempotencyReplaysExactResultAndRejectsMismatchedPayload() {
        LocalDate stayDate = LocalDate.now().plusDays(15);
        var cmd = new ReservationService.CreateDirectCommand(
                PROPERTY_ID, null, "IDEM-GUEST", "INR",
                List.of(new ReservationService.LineInput(ROOM_DLX, null, stayDate, 1, 850000, "INR")));

        var first = reservationService.createDirectReservation(cmd, "idem-replay-key-1");
        assertFalse(first.replayed());
        var replay = reservationService.createDirectReservation(cmd, "idem-replay-key-1");
        assertTrue(replay.replayed());
        assertEquals(first.reservation().id(), replay.reservation().id());

        var differentCmd = new ReservationService.CreateDirectCommand(
                PROPERTY_ID, null, "TAMPERED-GUEST", "INR",
                List.of(new ReservationService.LineInput(ROOM_DLX, null, stayDate, 2, 850000, "INR")));
        NexusException ex = assertThrows(NexusException.class,
                () -> reservationService.createDirectReservation(differentCmd, "idem-replay-key-1"));
        assertEquals("IDEMPOTENCY_HASH_MISMATCH", ex.getCode());
    }

    @Test
    void holdConversionIsAtomicAndPreventsDoubleConsumption() {
        LocalDate stayDate = LocalDate.now().plusDays(20);
        var hold = inventoryService.createHold(PROPERTY_ID,
                List.of(new InventoryService.NightDemand(ROOM_DLX, stayDate, 2)), 300);
        assertEquals(2, queryInt("SELECT held_qty FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, stayDate));

        var booking = reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(PROPERTY_ID, hold.holdId(), "HOLD-GUEST", "INR", null),
                "idem-hold-conv-1");
        assertEquals("CONFIRMED", booking.reservation().status());
        assertEquals(0, queryInt("SELECT held_qty FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, stayDate));
        assertEquals(2, queryInt("SELECT confirmed_direct FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, stayDate));

        NexusException ex = assertThrows(NexusException.class, () -> reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(PROPERTY_ID, hold.holdId(), "HOLD-DUP", "INR", null),
                "idem-hold-conv-2"));
        assertEquals("HOLD_UNAVAILABLE", ex.getCode());
    }

    @Test
    void cancelBeforeCreateCreatesTombstoneAndLateCreateIsIgnored() {
        LocalDate checkIn = LocalDate.now().plusDays(25);
        LocalDate checkOut = checkIn.plusDays(1);
        String extResId = "OTA-TOMB-" + UUID.randomUUID().toString().substring(0, 8);

        String cancelJson = """
                {"externalEventId":"ev-c-%s","externalReservationId":"%s","externalRevision":3,
                 "eventType":"CANCEL","externalRoomCode":"A-BLR-DLX","checkIn":"%s","checkOut":"%s","qty":2}
                """.formatted(extResId, extResId, checkIn, checkOut);
        String lateCreateJson = """
                {"externalEventId":"ev-a-%s","externalReservationId":"%s","externalRevision":1,
                 "eventType":"CREATE","externalRoomCode":"A-BLR-DLX","checkIn":"%s","checkOut":"%s","qty":2}
                """.formatted(extResId, extResId, checkIn, checkOut);

        ingestionService.enqueueWebhook("CHANNEL_A", cancelJson);
        ingestionService.processPendingMessages();
        ingestionService.enqueueWebhook("CHANNEL_A", lateCreateJson);
        ingestionService.processPendingMessages();

        assertEquals(0, queryInt("SELECT confirmed_channel FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, checkIn));
        String crStatus = jdbc.sql("SELECT status FROM core.channel_reservation WHERE external_reservation_id = :erid")
                .param("erid", extResId).query(String.class).single();
        assertEquals("CANCELLED", crStatus);
        String lateStatus = jdbc.sql("SELECT status FROM core.inbound_message WHERE external_event_id = :eid")
                .param("eid", "ev-a-" + extResId).query(String.class).single();
        assertEquals("STALE_IGNORED", lateStatus);
    }

    @Test
    void externalOtaBookingExceedingSupplyIsForceAcceptedWithOversellIncidentAndStopSell() {
        LocalDate checkIn = LocalDate.now().plusDays(30);
        LocalDate checkOut = checkIn.plusDays(1);
        // Exhaust all 10 rooms via direct booking first
        reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(
                        PROPERTY_ID, null, "DIRECT-BLOCK", "INR",
                        List.of(new ReservationService.LineInput(ROOM_DLX, null, checkIn, 10, 850000, "INR"))),
                "idem-exhaust-30");

        // External OTA confirms 2 rooms anyway — must NOT be dropped!
        String extResId = "OTA-OVR-" + UUID.randomUUID().toString().substring(0, 8);
        String createJson = """
                {"externalEventId":"ev-ovr-%s","externalReservationId":"%s","externalRevision":1,
                 "eventType":"CREATE","externalRoomCode":"A-BLR-DLX","checkIn":"%s","checkOut":"%s",
                 "qty":2,"unitPriceMinor":850000,"currency":"INR"}
                """.formatted(extResId, extResId, checkIn, checkOut);

        ingestionService.enqueueWebhook("CHANNEL_A", createJson);
        ingestionService.processPendingMessages();

        assertEquals(2, queryInt("SELECT confirmed_channel FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, checkIn));
        Boolean stopSell = jdbc.sql("SELECT stop_sell FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d")
                .param("rt", ROOM_DLX).param("d", Date.valueOf(checkIn)).query(Boolean.class).single();
        assertTrue(Boolean.TRUE.equals(stopSell), "Oversell must automatically trigger stop_sell=true");

        Integer openDeficit = jdbc.sql("""
                SELECT deficit_qty FROM core.oversell_incident
                WHERE room_type_id = :rt AND stay_date = :d AND incident_type = 'OVERSELL' AND status = 'OPEN'
                """)
                .param("rt", ROOM_DLX).param("d", Date.valueOf(checkIn)).query(Integer.class).single();
        assertEquals(2, openDeficit);
    }

    @Test
    void directModificationShiftsInventoryUsingCanonicalNetDelta() {
        LocalDate d1 = LocalDate.now().plusDays(35);
        LocalDate d2 = LocalDate.now().plusDays(36);
        var created = reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(
                        PROPERTY_ID, null, "MOD-GUEST", "INR",
                        List.of(new ReservationService.LineInput(ROOM_DLX, null, d1, 3, 850000, "INR"))),
                "idem-mod-1").reservation();

        var modified = reservationService.modifyDirectReservation(created.id(),
                new ReservationService.ModifyCommand(
                        List.of(new ReservationService.LineInput(ROOM_DLX, null, d2, 2, 850000, "INR")), 1L));
        assertEquals(2L, modified.version());
        assertEquals(0, queryInt("SELECT confirmed_direct FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, d1));
        assertEquals(2, queryInt("SELECT confirmed_direct FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, d2));
    }

    @Test
    void duplicateWebhookCreatesSingleReservationAndPayloadConflictRaisesIncident() {
        LocalDate checkIn = LocalDate.now().plusDays(40);
        LocalDate checkOut = checkIn.plusDays(1);
        String extResId = "OTA-DUP-" + UUID.randomUUID().toString().substring(0, 8);
        String evtId = "ev-dup-" + extResId;

        String body = """
                {"externalEventId":"%s","externalReservationId":"%s","externalRevision":1,
                 "eventType":"CREATE","externalRoomCode":"A-BLR-DLX","checkIn":"%s","checkOut":"%s",
                 "qty":1,"unitPriceMinor":850000,"currency":"INR"}
                """.formatted(evtId, extResId, checkIn, checkOut);

        var firstAck = ingestionService.enqueueWebhook("CHANNEL_A", body);
        var dupAck = ingestionService.enqueueWebhook("CHANNEL_A", body);
        assertFalse(firstAck.duplicate());
        assertTrue(dupAck.duplicate());
        ingestionService.processPendingMessages();
        assertEquals(1, queryInt("SELECT confirmed_channel FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, checkIn));

        // Same externalRevision=1 with a NEW eventId and DIFFERENT payload -> must flag PAYLOAD_CONFLICT
        String conflictingBody = """
                {"externalEventId":"ev-conf-%s","externalReservationId":"%s","externalRevision":1,
                 "eventType":"CREATE","externalRoomCode":"A-BLR-DLX","checkIn":"%s","checkOut":"%s",
                 "qty":4,"unitPriceMinor":990000,"currency":"INR"}
                """.formatted(extResId, extResId, checkIn, checkOut);
        ingestionService.enqueueWebhook("CHANNEL_A", conflictingBody);
        ingestionService.processPendingMessages();

        String conflictStatus = jdbc.sql("SELECT status FROM core.inbound_message WHERE external_event_id = :eid")
                .param("eid", "ev-conf-" + extResId).query(String.class).single();
        assertEquals("CONFLICT", conflictStatus);

        int conflictIncidents = jdbc.sql("""
                SELECT COUNT(*) FROM core.oversell_incident
                WHERE incident_type = 'PAYLOAD_CONFLICT' AND status = 'OPEN'
                """).query(Integer.class).single();
        assertTrue(conflictIncidents >= 1);
    }

    @Test
    void holdReaperReleasesExpiredInventoryAndRetentionPrunesOldOutboxRows() {
        LocalDate stayDate = LocalDate.now().plusDays(45);
        var hold = inventoryService.createHold(PROPERTY_ID,
                List.of(new InventoryService.NightDemand(ROOM_DLX, stayDate, 3)), 10);
        // Backdate expires_at to simulate elapsed TTL
        jdbc.sql("UPDATE core.inventory_hold SET expires_at = now() - interval '1 minute' WHERE id = :id")
                .param("id", hold.holdId()).update();

        inventoryService.expireStaleHolds();
        assertEquals(0, queryInt("SELECT held_qty FROM core.inventory_day WHERE room_type_id = :rt AND stay_date = :d", ROOM_DLX, stayDate));
        String holdStatus = jdbc.sql("SELECT status FROM core.inventory_hold WHERE id = :id")
                .param("id", hold.holdId()).query(String.class).single();
        assertEquals("EXPIRED", holdStatus);

        // Insert old PUBLISHED outbox row & verify retention prunes it
        UUID oldId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO core.outbox_event (id, aggregate_type, aggregate_id, event_type, topic, partition_key, headers, payload, status, published_at)
                VALUES (:id, 'TEST', 'old', 'inventory.changed.v1', 't', 'k', '{}'::jsonb, '{}'::jsonb, 'PUBLISHED', now() - interval '14 days')
                """).param("id", oldId).update();
        retentionJob.pruneExpiredRows();
        int remaining = jdbc.sql("SELECT COUNT(*) FROM core.outbox_event WHERE id = :id")
                .param("id", oldId).query(Integer.class).single();
        assertEquals(0, remaining);
    }

    @Test
    void minLosRestrictionRejectsShortDirectStayAndAllowsQualifiedStay() {
        LocalDate d1 = LocalDate.now().plusDays(50);
        LocalDate d2 = d1.plusDays(1);
        LocalDate d3 = d1.plusDays(2);
        inventoryService.bulkUpdateInventory(ROOM_DLX,
                new InventoryService.BulkInventoryUpdate(d1, d1, null, null, 3, null), null);

        NexusException ex = assertThrows(NexusException.class, () -> reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(
                        PROPERTY_ID, null, "SHORT-STAY", "INR",
                        List.of(new ReservationService.LineInput(ROOM_DLX, null, d1, 1, 850000, "INR"))),
                "idem-minlos-fail"));
        assertEquals("MIN_LOS_NOT_MET", ex.getCode());

        var ok = reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(
                        PROPERTY_ID, null, "LONG-STAY", "INR",
                        List.of(
                                new ReservationService.LineInput(ROOM_DLX, null, d1, 1, 850000, "INR"),
                                new ReservationService.LineInput(ROOM_DLX, null, d2, 1, 850000, "INR"),
                                new ReservationService.LineInput(ROOM_DLX, null, d3, 1, 850000, "INR"))),
                "idem-minlos-ok");
        assertEquals("CONFIRMED", ok.reservation().status());
    }

    @Test
    void bulkRateUpdateUpsertsMinorUnitsAndEnqueuesRateOutboxEvent() {
        UUID ratePlanId = UUID.fromString("bbbbbbbb-0000-0000-0000-000000000001");
        LocalDate d1 = LocalDate.now().plusDays(55);
        LocalDate d2 = d1.plusDays(1);

        var updated = rateController.bulkUpdateRates(ROOM_DLX,
                new RateController.BulkRateUpdateReq(ratePlanId, d1, d2, 1299000L, "INR"));
        assertEquals(2, updated.size());
        assertEquals(1299000L, updated.getFirst().priceMinor());

        int rateEvents = jdbc.sql("""
                SELECT COUNT(*) FROM core.outbox_event
                WHERE event_type = 'rate.changed.v1' AND partition_key = :pk
                """).param("pk", ROOM_DLX + ":" + ratePlanId + ":" + d1).query(Integer.class).single();
        assertEquals(1, rateEvents);
    }

    private int queryInt(String sql, UUID rt, LocalDate date) {
        return jdbc.sql(sql).param("rt", rt).param("d", Date.valueOf(date)).query(Integer.class).single();
    }

    private int queryInt(String sql, String pk) {
        return jdbc.sql(sql).param("pk", pk).query(Integer.class).single();
    }
}
