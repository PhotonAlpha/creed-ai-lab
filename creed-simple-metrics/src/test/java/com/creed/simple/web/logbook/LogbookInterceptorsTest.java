package com.creed.simple.web.logbook;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.zalando.logbook.Correlation;
import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.HttpResponse;
import org.zalando.logbook.Logbook;
import org.zalando.logbook.Precorrelation;
import org.zalando.logbook.Sink;

/**
 * {@link LogbookInterceptors}: what Logbook logs is what goes on the wire - the headers hc5 adds in MainClientExec
 * included - and a gzip response is logged decoded while the caller still gets it decoded by COMPRESS. A real client
 * against a JDK HttpServer, no Spring, no PKI.
 */
class LogbookInterceptorsTest {

    private HttpServer server;
    private final List<HttpRequest> requests = new CopyOnWriteArrayList<>();
    private final List<String> responseBodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void requestHalfShowsTheHeadersHc5AddsAndTheResponseBodyIsStillLogged() throws Exception {
        Logbook logbook = Logbook.builder().strategy(new ContentAwareBodyStrategy(List.of("application/json"), false, 500))
                .sink(new Sink() {
                    @Override
                    public void write(Precorrelation precorrelation, HttpRequest request) {
                        requests.add(request);
                    }

                    @Override
                    public void write(Correlation correlation, HttpRequest request, HttpResponse response)
                            throws java.io.IOException {
                        responseBodies.add(response.getBodyAsString());
                    }
                }).build();
        try (CloseableHttpClient client = LogbookInterceptors.addTo(HttpClients.custom(), logbook).build()) {
            HttpPost post = new HttpPost("http://127.0.0.1:" + server.getAddress().getPort() + "/echo");
            post.setEntity(new StringEntity("{\"q\":1}", ContentType.APPLICATION_JSON));
            String body = client.execute(post, response -> EntityUtils.toString(response.getEntity()));
            assertThat(body).isEqualTo("{\"ok\":true}");
        }

        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).getHeaders().keySet())
                .contains("Host", "Content-Length", "Content-Type", "User-Agent", "Accept-Encoding");
        assertThat(requests.get(0).getBodyAsString()).isEqualTo("{\"q\":1}");
        assertThat(responseBodies).containsExactly("{\"ok\":true}");
    }

    @Test
    void gzipResponseIsLoggedDecodedAndTheCallerStillReadsIt() throws Exception {
        server.createContext("/gz", exchange -> {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bytes)) {
                gz.write("{\"zipped\":true}".getBytes(StandardCharsets.UTF_8));
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, bytes.size());
            exchange.getResponseBody().write(bytes.toByteArray());
            exchange.close();
        });
        Logbook logbook = Logbook.builder().strategy(new ContentAwareBodyStrategy(List.of("application/json"), false, 500))
                .sink(new Sink() {
                    @Override
                    public void write(Precorrelation precorrelation, HttpRequest request) {
                    }

                    @Override
                    public void write(Correlation correlation, HttpRequest request, HttpResponse response)
                            throws java.io.IOException {
                        responseBodies.add(response.getBodyAsString());
                    }
                }).build();
        try (CloseableHttpClient client = LogbookInterceptors.addTo(HttpClients.custom(), logbook).build()) {
            String body = client.execute(
                    new org.apache.hc.client5.http.classic.methods.HttpGet(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/gz"),
                    response -> EntityUtils.toString(response.getEntity()));
            assertThat(body).isEqualTo("{\"zipped\":true}");
        }
        assertThat(responseBodies).containsExactly("{\"zipped\":true}");
    }
}
