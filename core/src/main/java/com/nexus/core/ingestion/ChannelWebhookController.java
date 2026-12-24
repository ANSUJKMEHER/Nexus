package com.nexus.core.ingestion;

import com.nexus.core.common.NexusException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;

@RestController
@RequestMapping("/v1/webhooks/channels")
public class ChannelWebhookController {
    private final ChannelIngestionService ingestion;
    private final IngestionProperties properties;
    private final Clock clock;

    public ChannelWebhookController(ChannelIngestionService ingestion,
                                    IngestionProperties properties,
                                    Clock clock) {
        this.ingestion = ingestion;
        this.properties = properties;
        this.clock = clock;
    }

    @PostMapping("/{channelCode}/events")
    public ResponseEntity<ChannelIngestionService.InboundAck> receiveEvent(
            @PathVariable String channelCode,
            @RequestHeader(value = "X-Nexus-Signature", required = false) String signature,
            @RequestHeader(value = "X-Nexus-Timestamp", required = false) String timestamp,
            @RequestBody String rawBody) {
        String secret = properties.getSecrets().get(channelCode.toUpperCase());
        if (secret == null) {
            throw NexusException.notFound("CHANNEL_NOT_FOUND", "Unknown channel: " + channelCode);
        }
        boolean valid = WebhookSignatureVerifier.verify(
                secret, timestamp, signature, rawBody, clock.instant(), properties.getMaxClockSkewSeconds());
        if (!valid) {
            throw NexusException.unauthorized("INVALID_WEBHOOK_SIGNATURE",
                    "HMAC-SHA256 signature verification failed or timestamp outside replay window.");
        }
        var ack = ingestion.enqueueWebhook(channelCode.toUpperCase(), rawBody);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ack);
    }
}
