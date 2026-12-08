package com.creed.simple.web;

import com.creed.simple.web.filter.CookieBlacklist;
import com.creed.simple.web.filter.CookieSanitizingFilter;
import jakarta.servlet.http.Cookie;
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

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The blacklist on a real Tomcat, over the wire: what business code sees, what the browser is told to delete, which
 * {@code Set-Cookie}s leave - and that the session cookie Tomcat itself manages is left alone.
 */
class CookieBlacklistTomcatTest {

    private Tomcat tomcat;
    private File base;
    private int port;

    @BeforeEach
    void start() throws LifecycleException, IOException {
        base = Files.createTempDirectory("cookie-blacklist-tomcat").toFile();
        tomcat = new Tomcat();
        tomcat.setBaseDir(base.getAbsolutePath());
        tomcat.setPort(0);
        Context context = tomcat.addContext("/simple", base.getAbsolutePath());

        Tomcat.addServlet(context, "business", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                String own = req.getParameter("headers");
                if (own != null) { // a busy response: n headers of its own
                    for (int i = 0; i < Integer.parseInt(own); i++) {
                        resp.addHeader("X-Biz-" + i, "v");
                    }
                    resp.getWriter().print("busy");
                    return;
                }
                req.getSession(true); // Tomcat adds JSESSIONID itself
                resp.addCookie(new Cookie("stickyId", "pay-1"));
                resp.addCookie(new Cookie("tracking", "t9"));
                String seen = req.getCookies() == null ? "" : Arrays.stream(req.getCookies())
                        .map(Cookie::getName).collect(Collectors.joining(","));
                resp.getWriter().print("cookies=" + seen + "; header=" + req.getHeader("Cookie"));
            }
        });
        context.addServletMappingDecoded("/camel/*", "business");

        FilterDef def = new FilterDef();
        def.setFilterName("cookieSanitizingFilter");
        def.setFilter(new CookieSanitizingFilter(
                new CookieBlacklist(true, List.of("tracking", "ab_*", "JSESSIONID"), true, true, List.of("/"), List.of(), 10)));
        context.addFilterDef(def);
        FilterMap map = new FilterMap();
        map.setFilterName("cookieSanitizingFilter");
        map.addURLPatternDecoded("/camel/*");
        context.addFilterMap(map);

        tomcat.getConnector(); // creates the default connector
        tomcat.start();
        port = tomcat.getConnector().getLocalPort();
    }

    @AfterEach
    void stop() throws LifecycleException {
        tomcat.stop();
        tomcat.destroy();
        org.springframework.util.FileSystemUtils.deleteRecursively(base);
    }

    @Test
    void overTheWire() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/simple/camel/api/orders"))
                        .header("Cookie", "stickyId=pay-0; _splunk_rum_sid=abc; ab_test=B; JSESSIONID=old")
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        // business code saw everything but the blacklisted ab_test - JSESSIONID too, although listed: never filtered
        assertThat(response.body()).isEqualTo(
                "cookies=stickyId,_splunk_rum_sid,JSESSIONID; header=stickyId=pay-0; _splunk_rum_sid=abc; JSESSIONID=old");

        List<String> setCookies = response.headers().allValues("Set-Cookie");
        // the browser is told to delete the blacklisted cookie it sent - on / and on the context path
        assertThat(setCookies).anyMatch(h -> h.startsWith("ab_test=; Path=/; Max-Age=0"))
                .anyMatch(h -> h.startsWith("ab_test=; Path=/simple; Max-Age=0"));
        // what the business set leaves, unless blacklisted
        assertThat(setCookies).anyMatch(h -> h.startsWith("stickyId=pay-1"))
                .noneMatch(h -> h.startsWith("tracking="));
        // the session cookie is Tomcat's: its new one goes out as it is, and it is never expired
        assertThat(setCookies).anyMatch(h -> h.startsWith("JSESSIONID=") && h.contains("Path=/simple"))
                .noneMatch(h -> h.startsWith("JSESSIONID=;"));
    }

    @Test
    void aBusyResponseStaysWithinTheHeaderLimitOnTheWire() throws Exception {
        HttpResponse<String> response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/simple/camel/api/orders?headers=22"))
                        .header("Cookie", "tracking=1; ab_1=1; ab_2=1; ab_3=1; ab_4=1")
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        int lines = response.headers().map().values().stream().mapToInt(List::size).sum();
        assertThat(response.body()).isEqualTo("busy");
        // 22 + one blacklisted cookie (2 expiries) + what Tomcat adds at commit (Content-Type, Content-Length, Date,
        // Keep-Alive, Connection); the other four cookies wait for a later request
        assertThat(response.headers().allValues("Set-Cookie")).hasSize(2);
        assertThat(lines).isLessThanOrEqualTo(30);
    }
}
