package com.creed.simple.web;

import com.creed.simple.web.filter.HeaderWhitelist;
import com.creed.simple.web.filter.HeaderWhitelistFilter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.FileSystemUtils;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/** The header whitelist on a real Tomcat, over the wire. */
class HeaderWhitelistTomcatTest {

    private Tomcat tomcat;
    private File base;
    private int port;

    @BeforeEach
    void start() throws LifecycleException, IOException {
        base = Files.createTempDirectory("header-whitelist-tomcat").toFile();
        tomcat = new Tomcat();
        tomcat.setBaseDir(base.getAbsolutePath());
        tomcat.setPort(0);
        Context context = tomcat.addContext("/simple", base.getAbsolutePath());

        Tomcat.addServlet(context, "business", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                TreeSet<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                seen.addAll(Collections.list(req.getHeaderNames()));
                resp.setHeader("Cache-Control", "no-store");
                resp.setHeader("X-Powered-By", "Camel");
                resp.addHeader("X-Internal-Route", "fetch-order");
                resp.setContentType("text/plain");
                resp.getWriter().print(String.join(",", seen) + "|auth=" + req.getHeader("Authorization"));
            }
        });
        context.addServletMappingDecoded("/camel/*", "business");

        FilterDef def = new FilterDef();
        def.setFilterName("headerWhitelistFilter");
        def.setFilter(new HeaderWhitelistFilter(new HeaderWhitelist(true,
                List.of("Accept", "X-Request-Id"), List.of("Cache-Control"))));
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
    void stop() throws LifecycleException {
        tomcat.stop();
        tomcat.destroy();
        FileSystemUtils.deleteRecursively(base);
    }

    @Test
    void overTheWire() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/simple/camel/api/orders"))
                        .header("Accept", "application/json")
                        .header("X-Request-Id", "r-1")
                        .header("Authorization", "Bearer secret")
                        .header("X-Internal-Debug", "true")
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        // business code saw only the whitelisted request headers (+ Host, always kept); the client's own
        // Connection / Content-Length / User-Agent are not listed, so they are gone too
        assertThat(response.body()).isEqualTo("Accept,Host,X-Request-Id|auth=null");

        // the whitelisted response header and the framing ones leave; the business' others do not;
        // what Tomcat adds at commit (Date) is out of the filter's reach
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/plain"));
        assertThat(response.headers().firstValue("X-Powered-By")).isEmpty();
        assertThat(response.headers().firstValue("X-Internal-Route")).isEmpty();
        assertThat(response.headers().firstValue("Date")).isPresent();
    }
}
