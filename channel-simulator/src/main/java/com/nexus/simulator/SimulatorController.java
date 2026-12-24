package com.nexus.simulator;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Exposes 3 heterogeneous simulated OTA APIs plus chaos/failure injection controls.
 */
@RestController
public class SimulatorController {
    private final SimulatorStore store;
    private final RestClient restClient;
    private final ObjectMapper mapper;
    private final String coreWebhookBaseUrl;
    private final Map<String, String> secrets;

    public SimulatorController(SimulatorStore store,
                               RestClient restClient,
                               ObjectMapper mapper,
                               @Value("${nexus.sim.core-webhook-base-url}") String coreWebhookBaseUrl,
                               @Value("${nexus.sim.secrets.CHANNEL_A}") String secretA,
                               @Value("${nexus.sim.secrets.CHANNEL_B}") String secretB,
                               @Value("${nexus.sim.secrets.CHANNEL_C}") String secretC) {
        this.store = store;
        this.restClient = restClient;
        this.mapper = mapper;
        this.coreWebhookBaseUrl = coreWebhookBaseUrl;
        this.secrets = Map.of("CHANNEL_A", secretA, "CHANNEL_B", secretB, "CHANNEL_C", secretC);
    }

    public record ChannelAReq(UUID roomTypeId, LocalDate stayDate, int available, int minLos, boolean stopSell, long version) {}
    public record ChannelBReq(String room_ref, String night, int allotment, boolean closed) {}
    public record ChannelCReq(int count, boolean stopSell, long seq) {}
    public record FaultUpdate(Boolean offline, Integer latencyMs, Double errorRate) {}
    public record DriftRequest(String channelCode, UUID roomTypeId, LocalDate stayDate, int corruptAvailable) {}
    public record EmitWebhookScenario(String channelCode, String scenario, String externalRoomCode,
                                      LocalDate checkIn, LocalDate checkOut, int qty) {}

    // --- Channel A: Modern version-fenced REST JSON ---
    @PutMapping("/sim/channel-a/inventory")
    public ResponseEntity<?> updateChannelA(@RequestBody ChannelAReq req) {
        ResponseEntity<?> fault = applyFaults("CHANNEL_A");
        if (fault != null) return fault;
        boolean accepted = store.putVersioned("CHANNEL_A", req.roomTypeId(), req.stayDate(),
                req.available(), req.stopSell(), req.version());
        return ResponseEntity.ok(Map.of("accepted", accepted, "version", req.version()));
    }

    // --- Channel B: Legacy snake_case, version-blind ---
    @PostMapping("/sim/channel-b/ari_update")
    public ResponseEntity<?> updateChannelB(@RequestBody ChannelBReq req) {
        ResponseEntity<?> fault = applyFaults("CHANNEL_B");
        if (fault != null) return fault;
        store.putBlind("CHANNEL_B", UUID.fromString(req.room_ref()), LocalDate.parse(req.night()),
                req.allotment(), req.closed());
        return ResponseEntity.ok(Map.of("status", "OK"));
    }

    // --- Channel C: Flaky path-param endpoint ---
    @PutMapping("/sim/channel-c/availability/{roomTypeId}/{stayDate}")
    public ResponseEntity<?> updateChannelC(@PathVariable UUID roomTypeId,
                                            @PathVariable LocalDate stayDate,
                                            @RequestBody ChannelCReq req) {
        ResponseEntity<?> fault = applyFaults("CHANNEL_C");
        if (fault != null) return fault;
        store.putVersioned("CHANNEL_C", roomTypeId, stayDate, req.count(), req.stopSell(), req.seq());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/sim/state/{channelCode}/{roomTypeId}/{stayDate}")
    public SimulatorStore.ChannelInventory getState(@PathVariable String channelCode,
                                                    @PathVariable UUID roomTypeId,
                                                    @PathVariable LocalDate stayDate) {
        return store.getState(channelCode.toUpperCase(), roomTypeId, stayDate);
    }

    // --- Chaos & Failure Injection Controls ---
    @GetMapping("/v1/sim/faults")
    public Map<String, SimulatorStore.FaultProfile> getFaults() {
        return store.allFaults();
    }

    @PutMapping("/v1/sim/faults/{channelCode}")
    public SimulatorStore.FaultProfile setFaults(@PathVariable String channelCode,
                                                 @RequestBody FaultUpdate req) {
        var fp = store.getFaults(channelCode.toUpperCase());
        if (req.offline() != null) fp.offline = req.offline();
        if (req.latencyMs() != null) fp.latencyMs = Math.max(0, req.latencyMs());
        if (req.errorRate() != null) fp.errorRate = Math.max(0.0, Math.min(1.0, req.errorRate()));
        return fp;
    }

    @PostMapping("/v1/sim/drift")
    public ResponseEntity<?> injectDrift(@RequestBody DriftRequest req) {
        store.putBlind(req.channelCode().toUpperCase(), req.roomTypeId(), req.stayDate(),
                req.corruptAvailable(), false);
        return ResponseEntity.ok(Map.of(
                "status", "DRIFT_INJECTED",
                "channelCode", req.channelCode().toUpperCase(),
                "corruptAvailable", req.corruptAvailable()
        ));
    }

    /**
     * Triggers signed webhook scenarios (DUPLICATE, OUT_OF_ORDER_CANCEL_FIRST, OVERSELL) directly against Nexus Core.
     */
    @PostMapping("/v1/sim/webhooks/scenario")
    public ResponseEntity<?> emitScenario(@RequestBody EmitWebhookScenario req) {
        String ch = req.channelCode().toUpperCase();
        String extResId = "OTA-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String checkIn = req.checkIn() != null ? req.checkIn().toString() : LocalDate.now().plusDays(5).toString();
        String checkOut = req.checkOut() != null ? req.checkOut().toString() : LocalDate.now().plusDays(7).toString();
        int qty = Math.max(1, req.qty());
        String roomCode = req.externalRoomCode() != null ? req.externalRoomCode() : defaultRoomCode(ch);

        List<String> emitted = new ArrayList<>();
        switch (req.scenario().toUpperCase()) {
            case "DUPLICATE" -> {
                String evtId = "EVT-" + UUID.randomUUID();
                sendSignedWebhook(ch, evtId, extResId, 1, "CREATE", roomCode, checkIn, checkOut, qty);
                sendSignedWebhook(ch, evtId, extResId, 1, "CREATE", roomCode, checkIn, checkOut, qty);
                emitted.add("Sent duplicate eventId=" + evtId + " twice");
            }
            case "OUT_OF_ORDER_CANCEL_FIRST" -> {
                sendSignedWebhook(ch, "EVT-C-" + UUID.randomUUID(), extResId, 3, "CANCEL", roomCode, checkIn, checkOut, qty);
                CompletableFuture.runAsync(() -> {
                    sleepQuiet(400);
                    sendSignedWebhook(ch, "EVT-A-" + UUID.randomUUID(), extResId, 1, "CREATE", roomCode, checkIn, checkOut, qty);
                });
                emitted.add("Sent CANCEL(rev=3) first, scheduled stale CREATE(rev=1) for " + extResId);
            }
            default -> {
                sendSignedWebhook(ch, "EVT-1-" + UUID.randomUUID(), extResId, 1, "CREATE", roomCode, checkIn, checkOut, qty);
                emitted.add("Sent CREATE(rev=1) for " + extResId + " qty=" + qty);
            }
        }
        return ResponseEntity.accepted().body(Map.of("externalReservationId", extResId, "actions", emitted));
    }

    private void sendSignedWebhook(String ch, String evtId, String extResId, long rev, String type,
                                   String roomCode, String checkIn, String checkOut, int qty) {
        try {
            String raw = mapper.writeValueAsString(Map.ofEntries(
                    Map.entry("externalEventId", evtId),
                    Map.entry("externalReservationId", extResId),
                    Map.entry("externalRevision", rev),
                    Map.entry("eventType", type),
                    Map.entry("externalRoomCode", roomCode),
                    Map.entry("checkIn", checkIn),
                    Map.entry("checkOut", checkOut),
                    Map.entry("qty", qty),
                    Map.entry("unitPriceMinor", 850000),
                    Map.entry("currency", "INR"),
                    Map.entry("guestRef", ch + "-SIM-GUEST")
            ));
            long ts = Instant.now().getEpochSecond();
            String sig = hmacSha256(secrets.getOrDefault(ch, "secret-channel-a-dev"), ts + "." + raw);
            restClient.post()
                    .uri(coreWebhookBaseUrl + "/v1/webhooks/channels/" + ch + "/events")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Nexus-Timestamp", String.valueOf(ts))
                    .header("X-Nexus-Signature", sig)
                    .body(raw)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            throw new IllegalStateException("Webhook emit failed: " + e.getMessage(), e);
        }
    }

    private ResponseEntity<?> applyFaults(String channelCode) {
        var fp = store.getFaults(channelCode);
        if (fp.latencyMs > 0) sleepQuiet(fp.latencyMs);
        if (fp.offline) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", channelCode + " simulated outage"));
        }
        if (fp.errorRate > 0 && ThreadLocalRandom.current().nextDouble() < fp.errorRate) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", channelCode + " random simulated 502"));
        }
        return null;
    }

    private static String defaultRoomCode(String ch) {
        return switch (ch) {
            case "CHANNEL_B" -> "B_BLR_KING";
            case "CHANNEL_C" -> "C-101-DLX";
            default -> "A-BLR-DLX";
        };
    }

    private static String hmacSha256(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    private static void sleepQuiet(int ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
