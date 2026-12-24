package com.nexus.distribution.channel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/**
 * Anti-corruption layer translating internal ARI snapshots into heterogeneous partner contracts:
 * - CHANNEL_A: Modern REST JSON with monotonic version fencing
 * - CHANNEL_B: Legacy snake_case contract (version-blind!)
 * - CHANNEL_C: Flaky high-latency partner endpoint
 */
@Component
public class ChannelAdapterRouter {
    private final RestClient restClient;
    private final String simulatorBaseUrl;

    public ChannelAdapterRouter(RestClient restClient,
                                @Value("${nexus.simulator-base-url}") String simulatorBaseUrl) {
        this.restClient = restClient;
        this.simulatorBaseUrl = simulatorBaseUrl;
    }

    public record PushCommand(String channelCode, UUID propertyId, UUID roomTypeId, LocalDate stayDate,
                              long version, int availableQty, int minLos, boolean stopSell) {}

    public void pushAri(PushCommand cmd) {
        switch (cmd.channelCode()) {
            case "CHANNEL_A" -> restClient.put()
                    .uri(simulatorBaseUrl + "/sim/channel-a/inventory")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "roomTypeId", cmd.roomTypeId().toString(),
                            "stayDate", cmd.stayDate().toString(),
                            "available", Math.max(0, cmd.availableQty()),
                            "minLos", cmd.minLos(),
                            "stopSell", cmd.stopSell(),
                            "version", cmd.version()
                    ))
                    .retrieve()
                    .toBodilessEntity();

            case "CHANNEL_B" -> restClient.post()
                    .uri(simulatorBaseUrl + "/sim/channel-b/ari_update")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "room_ref", cmd.roomTypeId().toString(),
                            "night", cmd.stayDate().toString(),
                            "allotment", Math.max(0, cmd.availableQty()),
                            "closed", cmd.stopSell()
                    ))
                    .retrieve()
                    .toBodilessEntity();

            case "CHANNEL_C" -> restClient.put()
                    .uri(simulatorBaseUrl + "/sim/channel-c/availability/{roomTypeId}/{stayDate}",
                            cmd.roomTypeId(), cmd.stayDate())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "count", Math.max(0, cmd.availableQty()),
                            "stopSell", cmd.stopSell(),
                            "seq", cmd.version()
                    ))
                    .retrieve()
                    .toBodilessEntity();

            default -> throw new NonRetryableChannelException("Unsupported channel code: " + cmd.channelCode());
        }
    }

    public Integer fetchChannelAvailability(String channelCode, UUID roomTypeId, LocalDate stayDate) {
        record SimState(int available, boolean stopSell, Long version) {}
        SimState state = restClient.get()
                .uri(simulatorBaseUrl + "/sim/state/{channelCode}/{roomTypeId}/{stayDate}",
                        channelCode, roomTypeId, stayDate)
                .retrieve()
                .body(SimState.class);
        return state != null ? state.available() : null;
    }

    public static boolean isNonRetryable(Throwable ex) {
        if (ex instanceof NonRetryableChannelException) return true;
        if (ex instanceof HttpClientErrorException httpEx) {
            int code = httpEx.getStatusCode().value();
            // 429 (Too Many Requests) and 408 (Timeout) ARE retryable; other 4xx are contract/client errors
            return code >= 400 && code < 500 && code != 429 && code != 408;
        }
        return false;
    }

    public static class NonRetryableChannelException extends RuntimeException {
        public NonRetryableChannelException(String message) {
            super(message);
        }
    }
}
