package com.creed.simple.audit;

import com.creed.simple.web.filter.HeaderWhitelist;
import com.creed.simple.web.filter.HeaderWhitelistFilter;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.servlet.CamelHttpTransportServlet;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link AuditEventRoutePolicyFactory} behind a real {@code CamelHttpTransportServlet} and the header whitelist. */
class AuditEventCaptureCamelTest {

    @TempDir
    Path base;

    private final List<AuditEvent> stored = new CopyOnWriteArrayList<>();
    private AuditEventRecorder recorder;
    private DefaultCamelContext camel;
    private Tomcat tomcat;

    @BeforeEach
    void start() throws Exception {
        AuditEventProperties.Capture capture = new AuditEventProperties.Capture(true, Set.of("authorization", "Cookie"),
                100, 10, Duration.ofMinutes(1)); // stored by close() only
        AuditEventProperties properties = new AuditEventProperties(capture, URI.create("http://unused"),
                Duration.ofSeconds(1), new AuditEventProperties.Sync(false, null, 1, 1));
        recorder = new AuditEventRecorder(new AuditEventClient(properties) {
            @Override
            public void store(List<AuditEvent> events) {
                stored.addAll(events);
            }
        }, capture);

        camel = new DefaultCamelContext();
        camel.addRoutePolicyFactory(
                new AuditEventRoutePolicyFactory(recorder, capture.maskedHeaders(), "creed-simple-metrics", "pod-1"));
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("servlet:/api/branches?servletName=CamelServlet")
                        .removeHeaders("*")
                        .multicast().parallelProcessing().to("direct:a", "direct:b").end()
                        .wireTap("direct:a").copy(false).end()
                        .setHeader("CamelHttpResponseCode", constant(201)).setBody(constant("ok"));
                from("direct:a").to("direct:b");
                from("direct:b").setBody(constant("b"));
                from("servlet:/api/fails?servletName=CamelServlet").throwException(new IllegalStateException("boom"));
            }
        });
        camel.start();

        tomcat = new Tomcat();
        tomcat.setBaseDir(base.toString());
        tomcat.setPort(0);
        Context context = tomcat.addContext("/simple", base.toString());
        Tomcat.addServlet(context, "CamelServlet", new CamelHttpTransportServlet()).setLoadOnStartup(1);
        context.addServletMappingDecoded("/*", "CamelServlet");
        addFilter(context, "trace", (request, response, chain) -> {
            ((jakarta.servlet.http.HttpServletResponse) response).setHeader("traceId", "t-1");
            chain.doFilter(request, response);
        });
        addFilter(context, "whitelist", new HeaderWhitelistFilter(new HeaderWhitelist(true, List.of("Accept"), List.of())));
        tomcat.getConnector();
        tomcat.start();
    }

    @AfterEach
    void stop() throws Exception {
        tomcat.stop();
        tomcat.destroy();
        camel.stop();
        recorder.close();
    }

    @Test
    void oneEventPerRequestHoweverManyRoutesItRuns() throws Exception {
        assertThat(get("/simple/api/branches?token=secret")).isEqualTo(201);
        recorder.close();

        assertThat(stored).singleElement().satisfies(event -> {
            assertThat(event.eventId()).hasSize(36);
            assertThat(event.method()).isEqualTo("GET");
            assertThat(event.path()).isEqualTo("/simple/api/branches");
            assertThat(event.status()).isEqualTo(201);
            assertThat(event.clientIp()).isEqualTo("127.0.0.1");
            assertThat(event.forwardedFor()).isEqualTo("1.2.3.4");
            assertThat(event.traceId()).isEqualTo("t-1");
            assertThat(event.headers().get("X-Two")).as("blocked by the whitelist, still audited").containsExactly("a", "b");
            assertThat(event.headers().get("Authorization")).containsExactly("***");
            assertThat(event.toString()).doesNotContain("secret");
        });
    }

    @Test
    void aFailedRequestHasTheStatusTheClientGot() throws Exception {
        assertThat(get("/simple/api/fails")).isEqualTo(500);
        recorder.close();
        assertThat(stored).singleElement().extracting(AuditEvent::status).isEqualTo(500);
    }

    @Test
    void aRequestNoRouteTakesIsNotAnEvent() throws Exception {
        assertThat(get("/simple/api/unknown")).isEqualTo(404);
        recorder.close();
        assertThat(stored).isEmpty();
    }

    private int get(String path) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + path);
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(uri).header("Authorization", "Bearer secret")
                    .header("X-Forwarded-For", "1.2.3.4").header("X-Two", "a").header("X-Two", "b").build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    private static void addFilter(Context context, String name, jakarta.servlet.Filter filter) {
        FilterDef def = new FilterDef();
        def.setFilterName(name);
        def.setFilter(filter);
        context.addFilterDef(def);
        FilterMap map = new FilterMap();
        map.setFilterName(name);
        map.addURLPatternDecoded("/*");
        context.addFilterMap(map);
    }
}
