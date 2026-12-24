package com.nexus.core.ingestion;

import com.nexus.core.common.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ChannelWebhookControllerTest {

    private static final Instant FIXED_NOW = Instant.ofEpochSecond(1_766_580_000L);
    private static final String SECRET = "unit-test-channel-a-secret";

    private MockMvc buildMvc(ChannelIngestionService ingestion) {
        IngestionProperties props = new IngestionProperties();
        props.setMaxClockSkewSeconds(300);
        props.setSecrets(Map.of("CHANNEL_A", SECRET));
        var controller = new ChannelWebhookController(ingestion, props, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void rejectsMissingOrInvalidSignatureWith401ProblemDetail() throws Exception {
        ChannelIngestionService ingestion = mock(ChannelIngestionService.class);
        MockMvc mvc = buildMvc(ingestion);

        mvc.perform(post("/v1/webhooks/channels/CHANNEL_A/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalEventId\":\"e1\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_WEBHOOK_SIGNATURE"));

        mvc.perform(post("/v1/webhooks/channels/CHANNEL_A/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Nexus-Timestamp", String.valueOf(FIXED_NOW.getEpochSecond()))
                        .header("X-Nexus-Signature", "deadbeef")
                        .content("{\"externalEventId\":\"e1\"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(ingestion);
    }

    @Test
    void acceptsValidHmacWithinReplayWindowWith202() throws Exception {
        ChannelIngestionService ingestion = mock(ChannelIngestionService.class);
        UUID msgId = UUID.randomUUID();
        when(ingestion.enqueueWebhook(eq("CHANNEL_A"), anyString()))
                .thenReturn(new ChannelIngestionService.InboundAck(msgId, "ACCEPTED", false));

        MockMvc mvc = buildMvc(ingestion);
        String body = "{\"externalEventId\":\"e1\",\"externalReservationId\":\"r1\",\"externalRevision\":1,\"eventType\":\"CREATE\"}";
        String sig = WebhookSignatureVerifier.sign(SECRET, FIXED_NOW.getEpochSecond(), body);

        mvc.perform(post("/v1/webhooks/channels/CHANNEL_A/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Nexus-Timestamp", String.valueOf(FIXED_NOW.getEpochSecond()))
                        .header("X-Nexus-Signature", sig)
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.duplicate").value(false));
    }

    @Test
    void returns404ForUnknownChannel() throws Exception {
        ChannelIngestionService ingestion = mock(ChannelIngestionService.class);
        MockMvc mvc = buildMvc(ingestion);

        mvc.perform(post("/v1/webhooks/channels/UNKNOWN_OTA/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CHANNEL_NOT_FOUND"));
    }
}
