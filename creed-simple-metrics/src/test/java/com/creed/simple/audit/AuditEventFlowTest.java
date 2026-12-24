package com.creed.simple.audit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Recorder → store → sync → downstream, over HTTP against an in-memory stand-in for both systems. */
class AuditEventFlowTest {

    private final JsonMapper json = JsonMapper.shared();
    private final List<JsonNode> stored = new CopyOnWriteArrayList<>();
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final List<String> received = new CopyOnWriteArrayList<>();
    private volatile int storeStatus = 200;
    private volatile int downstreamStatus = 202;

    private HttpServer server;
    private AuditEventProperties properties;
    private AuditEventClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/store/audit-events", x -> {
            if (storeStatus == 200) {
                json.readTree(x.getRequestBody().readAllBytes()).get("events").forEach(stored::add);
            }
            answer(x, storeStatus, "{}");
        });
        server.createContext("/store/audit-events/pending", x -> {
            int limit = Integer.parseInt(x.getRequestURI().getQuery().replace("limit=", ""));
            answer(x, 200, json.writeValueAsString(stored.stream()
                    .filter(e -> !sent.contains(e.get("eventId").asString())).limit(limit).toList()));
        });
        server.createContext("/store/audit-events/sent", x -> {
            json.readTree(x.getRequestBody().readAllBytes()).get("eventIds").forEach(id -> sent.add(id.asString()));
            answer(x, 200, "{}");
        });
        server.createContext("/downstream", x -> {
            json.readTree(x.getRequestBody().readAllBytes()).forEach(e -> received.add(e.get("eventId").asString()));
            answer(x, downstreamStatus, "");
        });
        server.start();
        String base = "http://localhost:" + server.getAddress().getPort();
        properties = new AuditEventProperties(
                new AuditEventProperties.Capture(true, Set.of("authorization", "Cookie"), 5, 2, Duration.ofMillis(50)),
                URI.create(base + "/store"), Duration.ofSeconds(5),
                new AuditEventProperties.Sync(true, URI.create(base + "/downstream"), 2, 10));
        client = new AuditEventClient(properties);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void eventsWaitWhileTheStoreIsAway() throws Exception {
        storeStatus = 503;
        AuditEventRecorder recorder = new AuditEventRecorder(client, properties.capture());
        List<String> ids = record(recorder, 3);
        Thread.sleep(300);
        assertThat(stored).isEmpty();
        storeStatus = 200;
        recorder.close();
        assertThat(stored).extracting(e -> e.get("eventId").asString()).containsExactlyElementsOf(ids);
    }

    @Test
    void theSyncSendsEverythingPendingOnce() throws Exception {
        List<String> ids = store(5);
        AuditEventSync sync = new AuditEventSync(client, properties.sync());
        assertThat(sync.run()).isEqualTo(5);
        assertThat(received).containsExactlyElementsOf(ids);
        assertThat(sync.run()).isZero();
        assertThat(received).hasSize(5);
    }

    @Test
    void whatTheDownstreamRefusedStaysPending() throws Exception {
        List<String> ids = store(3);
        downstreamStatus = 500;
        AuditEventSync sync = new AuditEventSync(client, properties.sync());
        assertThatThrownBy(sync::run).isInstanceOf(RestClientException.class);
        assertThat(sent).isEmpty();
        received.clear();
        downstreamStatus = 200;
        assertThat(sync.run()).isEqualTo(3);
        assertThat(received).containsExactlyElementsOf(ids);
    }

    @Test
    void syncWithoutADownstreamUrlIsRefused() {
        assertThatThrownBy(() -> new AuditEventProperties.Sync(true, URI.create(""), 1, 1))
                .hasMessageContaining("downstream-url");
    }

    private List<String> store(int count) throws InterruptedException {
        AuditEventRecorder recorder = new AuditEventRecorder(client, properties.capture());
        List<String> ids = record(recorder, count);
        recorder.close();
        return ids;
    }

    private static List<String> record(AuditEventRecorder recorder, int count) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add("e-" + i);
            recorder.record(new AuditEvent("e-" + i, "2026-12-24T08:00:00Z", "s", "i", "GET", "/p", "ip", null, 200, 1, null,
                    java.util.Map.of()));
        }
        return ids;
    }

    private static void answer(HttpExchange x, int status, String body) throws IOException {
        x.getRequestBody().readAllBytes();
        x.getResponseHeaders().add("Content-Type", "application/json");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            x.getResponseBody().write(bytes);
        }
        x.close();
    }
}
