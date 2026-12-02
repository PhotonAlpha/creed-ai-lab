package com.creed.simple.web;

import com.creed.simple.web.filter.HeaderWhitelist;
import com.creed.simple.web.filter.HeaderWhitelistFilter;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.servlet.CamelHttpTransportServlet;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.FileSystemUtils;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The header whitelist in front of a real {@link CamelHttpTransportServlet}: the servlet binding copies request headers
 * into the exchange through {@code getHeaderNames} / {@code getHeaders}, and writes exchange headers back through
 * {@code setHeader} / {@code addHeader} - both through the filter's wrappers. Query parameters are not headers.
 */
class HeaderWhitelistCamelTest {

    private DefaultCamelContext camel;
    private Tomcat tomcat;
    private File base;
    private int port;

    @BeforeEach
    void start() throws Exception {
        camel = new DefaultCamelContext();
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("servlet:/api/echo?servletName=CamelServlet").process(exchange -> {
                    TreeSet<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                    exchange.getMessage().getHeaders().keySet().stream()
                            .filter(k -> !k.startsWith("Camel") && !k.startsWith("org.apache.camel")).forEach(seen::add);
                    exchange.getMessage().setBody(String.join(",", seen));
                    exchange.getMessage().removeHeaders("*", "Camel*");
                    exchange.getMessage().setHeader("ETag", "\"v1\"");              // whitelisted
                    exchange.getMessage().setHeader("X-Internal-Route", "echo");    // not
                    exchange.getMessage().setHeader("Content-Type", "text/plain");
                });
            }
        });
        camel.start();

        base = Files.createTempDirectory("header-whitelist-camel").toFile();
        tomcat = new Tomcat();
        tomcat.setBaseDir(base.getAbsolutePath());
        tomcat.setPort(0);
        Context context = tomcat.addContext("/simple", base.getAbsolutePath());
        Wrapper servlet = Tomcat.addServlet(context, "CamelServlet", new CamelHttpTransportServlet());
        servlet.setLoadOnStartup(1);
        context.addServletMappingDecoded("/camel/*", "CamelServlet");

        FilterDef def = new FilterDef();
        def.setFilterName("headerWhitelistFilter");
        def.setFilter(new HeaderWhitelistFilter(new HeaderWhitelist(true,
                List.of("Accept", "X-Request-Id"), List.of("ETag"))));
        context.addFilterDef(def);
        FilterMap map = new FilterMap();
        map.setFilterName("headerWhitelistFilter");
        map.addURLPatternDecoded("/camel/*");
        context.addFilterMap(map);

        tomcat.getConnector();
        tomcat.start();
        port = tomcat.getConnector().getLocalPort();
    }

    @AfterEach
    void stop() throws Exception {
        tomcat.stop();
        tomcat.destroy();
        camel.stop();
        FileSystemUtils.deleteRecursively(base);
    }

    @Test
    void theExchangeOnlyGetsWhitelistedHeadersAndOnlyWhitelistedOnesGoBack() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/simple/camel/api/echo?cluster=order"))
                        .header("Accept", "text/plain")
                        .header("X-Request-Id", "r-1")
                        .header("Authorization", "Bearer secret")
                        .header("X-Internal-Debug", "true")
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        // request: Authorization / X-Internal-Debug never reached the exchange; the query parameter did
        assertThat(response.body().split(",")).contains("Accept", "X-Request-Id", "Host", "cluster")
                .doesNotContain("Authorization", "X-Internal-Debug", "User-Agent");
        // response: Camel wrote ETag and X-Internal-Route through the wrapper - only ETag left
        assertThat(response.headers().firstValue("ETag")).contains("\"v1\"");
        assertThat(response.headers().firstValue("X-Internal-Route")).isEmpty();
    }
}
