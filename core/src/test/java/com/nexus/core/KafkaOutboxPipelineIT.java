package com.nexus.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.contracts.EventEnvelope;
import com.nexus.core.outbox.OutboxPublisher;
import com.nexus.core.reservation.ReservationService;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full real PostgreSQL 17 + real Apache Kafka (KRaft native) end-to-end outbox proof:
 * Direct booking -> atomic DB commit -> outbox_event PENDING -> OutboxPublisher -> Kafka topic -> PUBLISHED!
 */
@SpringBootTest(properties = {
        "nexus.scheduling.enabled=false",
        "nexus.outbox.enabled=true"
})
@Testcontainers(disabledWithoutDocker = true)
class KafkaOutboxPipelineIT {

    private static final UUID PROPERTY_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ROOM_DLX = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("nexus")
            .withUsername("postgres")
            .withPassword("postgres");

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka-native:3.8.0");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=core");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @Autowired ReservationService reservationService;
    @Autowired OutboxPublisher outboxPublisher;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcClient jdbc;

    @Test
    void bookingWritesOutboxAndPublisherDeliversToRealKafkaKraftBroker() {
        LocalDate stayDate = LocalDate.now().plusDays(18);
        reservationService.createDirectReservation(
                new ReservationService.CreateDirectCommand(
                        PROPERTY_ID, null, "KAFKA-E2E-GUEST", "INR",
                        List.of(new ReservationService.LineInput(ROOM_DLX, null, stayDate, 1, 850000, "INR"))),
                "idem-kafka-e2e-1");

        assertTrue(outboxPublisher.countPending() >= 2, "Expected inventory + reservation outbox rows pending");

        // Trigger outbox drain explicitly against real Kafka KRaft broker
        outboxPublisher.publishPending();
        assertEquals(0L, outboxPublisher.countPending(), "All outbox events should be marked PUBLISHED");

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "nexus-it-verifier-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        boolean foundInventoryEvent = false;
        String expectedKey = ROOM_DLX + ":" + stayDate;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(EventEnvelope.TOPIC_INVENTORY_CHANGED));
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && !foundInventoryEvent) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (var rec : records) {
                    if (expectedKey.equals(rec.key())) {
                        try {
                            var node = mapper.readTree(rec.value());
                            if ("inventory.changed.v1".equals(node.path("eventType").asText())) {
                                foundInventoryEvent = true;
                                break;
                            }
                        } catch (Exception ignored) {
                            // Ignore unrelated/malformed messages
                        }
                    }
                }
            }
        }
        assertTrue(foundInventoryEvent, "Expected inventory.changed.v1 event on real Kafka topic");
    }
}
