package com.nexus.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.nexus.contracts.EventEnvelope;
import com.nexus.contracts.InventoryChangedEvent;
import com.nexus.contracts.RateChangedEvent;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract test verifying Java event records strictly conform to contracts/schemas/inventory-changed-v1.schema.json.
 */
class InventoryEventContractTest {

    @Test
    void inventoryChangedEnvelopeMatchesJsonSchemaDraft202012() throws Exception {
        Path schemaPath = Path.of("../contracts/schemas/inventory-changed-v1.schema.json");
        if (!Files.exists(schemaPath)) {
            schemaPath = Path.of("contracts/schemas/inventory-changed-v1.schema.json");
        }
        String schemaJson = Files.readString(schemaPath);

        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        JsonSchema schema = factory.getSchema(schemaJson);

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        var event = new InventoryChangedEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                LocalDate.of(2026, 12, 25),
                42L,
                7,
                7,
                10,
                0,
                1,
                false,
                "DIRECT_BOOKING"
        );
        var envelope = new EventEnvelope<>(
                UUID.randomUUID(),
                "inventory.changed.v1",
                1,
                Instant.now(),
                event.partitionKey(),
                Map.of(EventEnvelope.TRACEPARENT_HEADER, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"),
                event
        );

        String json = mapper.writeValueAsString(envelope);
        Set<ValidationMessage> errors = schema.validate(mapper.readTree(json));
        assertTrue(errors.isEmpty(), "Contract violations found: " + errors);
    }

    @Test
    void rateChangedEnvelopeMatchesJsonSchemaDraft202012() throws Exception {
        Path schemaPath = Path.of("../contracts/schemas/rate-changed-v1.schema.json");
        if (!Files.exists(schemaPath)) {
            schemaPath = Path.of("contracts/schemas/rate-changed-v1.schema.json");
        }
        String schemaJson = Files.readString(schemaPath);

        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        JsonSchema schema = factory.getSchema(schemaJson);

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        var event = new RateChangedEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                LocalDate.of(2026, 12, 25),
                950000L,
                "INR",
                "MANUAL_RATE_UPDATE"
        );
        var envelope = new EventEnvelope<>(
                UUID.randomUUID(),
                "rate.changed.v1",
                1,
                Instant.now(),
                event.partitionKey(),
                Map.of(),
                event
        );

        String json = mapper.writeValueAsString(envelope);
        Set<ValidationMessage> errors = schema.validate(mapper.readTree(json));
        assertTrue(errors.isEmpty(), "Rate contract violations found: " + errors);
    }
}
