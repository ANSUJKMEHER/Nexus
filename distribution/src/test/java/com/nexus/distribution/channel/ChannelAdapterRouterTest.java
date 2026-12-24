package com.nexus.distribution.channel;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the anti-corruption layer emits distinct partner wire formats
 * (Channel A versioned camelCase, Channel B legacy snake_case version-blind, Channel C path-param seq).
 */
class ChannelAdapterRouterTest {

    private HttpServer server;
    private int port;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastMethod.set(exchange.getRequestMethod());
            lastPath.set(exchange.getRequestURI().getPath());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void translatesInternalAriToDistinctChannelWireContracts() {
        ChannelAdapterRouter router = new ChannelAdapterRouter(RestClient.create(), "http://127.0.0.1:" + port);
        UUID prop = UUID.randomUUID();
        UUID room = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 12, 25);

        // Channel A: PUT camelCase JSON with monotonic version fencing
        router.pushAri(new ChannelAdapterRouter.PushCommand("CHANNEL_A", prop, room, date, 14L, 6, 2, false));
        assertEquals("PUT", lastMethod.get());
        assertEquals("/sim/channel-a/inventory", lastPath.get());
        assertTrue(lastBody.get().contains("\"version\":14"));
        assertTrue(lastBody.get().contains("\"available\":6"));
        assertTrue(lastBody.get().contains("\"minLos\":2"));

        // Channel B: POST legacy snake_case JSON (version-blind — must NOT send version field!)
        router.pushAri(new ChannelAdapterRouter.PushCommand("CHANNEL_B", prop, room, date, 14L, -3, 1, true));
        assertEquals("POST", lastMethod.get());
        assertEquals("/sim/channel-b/ari_update", lastPath.get());
        assertTrue(lastBody.get().contains("\"room_ref\":\"" + room + "\""));
        assertTrue(lastBody.get().contains("\"allotment\":0"), "Negative oversell availability must clamp to 0 on external OTAs");
        assertTrue(lastBody.get().contains("\"closed\":true"));
        assertFalse(lastBody.get().contains("version"));

        // Channel C: PUT path-param endpoint with seq
        router.pushAri(new ChannelAdapterRouter.PushCommand("CHANNEL_C", prop, room, date, 14L, 5, 1, false));
        assertEquals("PUT", lastMethod.get());
        assertEquals("/sim/channel-c/availability/" + room + "/" + date, lastPath.get());
        assertTrue(lastBody.get().contains("\"seq\":14"));
        assertTrue(lastBody.get().contains("\"count\":5"));
    }
}
