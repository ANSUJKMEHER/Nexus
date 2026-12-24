package com.nexus.distribution.sync;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.contracts.EventEnvelope;
import com.nexus.contracts.InventoryChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Fast, non-blocking Kafka consumer.
 * NEVER performs external HTTP calls on the consumer thread!
 * Coalesces bursts into distribution.channel_sync_state using monotonic version fencing.
 */
@Component
public class InventoryEventConsumer {
    private static final Logger log = LoggerFactory.getLogger(InventoryEventConsumer.class);
    public static final List<String> ACTIVE_CHANNELS = List.of("CHANNEL_A", "CHANNEL_B", "CHANNEL_C");
    private static final String CONSUMER_NAME = "inventory-sync-coalescer";

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public InventoryEventConsumer(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @KafkaListener(topics = EventEnvelope.TOPIC_INVENTORY_CHANGED, groupId = "${spring.kafka.consumer.group-id}")
    @Transactional
    public void onInventoryChanged(String messageJson) {
        try {
            EventEnvelope<InventoryChangedEvent> envelope = mapper.readValue(
                    messageJson, new TypeReference<>() {});

            // Defense in depth: deduplicate exact Kafka redeliveries by eventId
            int claimed = jdbc.sql("""
                    INSERT INTO distribution.processed_event (consumer_name, event_id)
                    VALUES (:consumer, :eventId)
                    ON CONFLICT (consumer_name, event_id) DO NOTHING
                    """)
                    .param("consumer", CONSUMER_NAME)
                    .param("eventId", envelope.eventId())
                    .update();
            if (claimed == 0) {
                return;
            }

            InventoryChangedEvent ev = envelope.payload();
            for (String channel : ACTIVE_CHANNELS) {
                upsertDesiredState(channel, ev.propertyId(), ev.roomTypeId(), ev.stayDate(),
                        ev.version(), ev.availableQty(), ev.minLos(), ev.stopSell());
            }
        } catch (Exception ex) {
            log.error("Poison inventory event routed to DLQ: {}", ex.getMessage());
            jdbc.sql("""
                    INSERT INTO distribution.dead_letter_item
                        (id, channel_code, reason_code, error_message, payload, status)
                    VALUES (:id, 'ALL', 'POISON_EVENT', :err, CAST(:payload AS jsonb), 'OPEN')
                    """)
                    .param("id", UUID.randomUUID())
                    .param("err", ex.getMessage())
                    .param("payload", messageJson.startsWith("{") ? messageJson : "{\"raw\":true}")
                    .update();
        }
    }

    public void upsertDesiredState(String channelCode, UUID propertyId, UUID roomTypeId,
                                   java.time.LocalDate stayDate, long version,
                                   int available, int minLos, boolean stopSell) {
        jdbc.sql("""
                INSERT INTO distribution.channel_sync_state (
                    channel_code, room_type_id, stay_date, property_id,
                    desired_version, desired_available, desired_min_los, desired_stop_sell,
                    acked_version, sync_status, attempt_count, next_attempt_at, updated_at
                )
                VALUES (
                    :ch, :rt, :d, :pid,
                    :ver, :avail, :minLos, :stopSell,
                    0, 'PENDING', 0, :now, :now
                )
                ON CONFLICT (channel_code, room_type_id, stay_date) DO UPDATE
                SET desired_version   = EXCLUDED.desired_version,
                    desired_available = EXCLUDED.desired_available,
                    desired_min_los   = EXCLUDED.desired_min_los,
                    desired_stop_sell = EXCLUDED.desired_stop_sell,
                    sync_status       = CASE
                        WHEN EXCLUDED.desired_version > distribution.channel_sync_state.acked_version
                        THEN 'PENDING'
                        ELSE distribution.channel_sync_state.sync_status
                    END,
                    attempt_count     = 0,
                    next_attempt_at   = :now,
                    updated_at        = :now
                WHERE EXCLUDED.desired_version > distribution.channel_sync_state.desired_version
                """)
                .param("ch", channelCode)
                .param("rt", roomTypeId)
                .param("d", Date.valueOf(stayDate))
                .param("pid", propertyId)
                .param("ver", version)
                .param("avail", available)
                .param("minLos", minLos)
                .param("stopSell", stopSell)
                .param("now", Timestamp.from(Instant.now()))
                .update();
    }
}
