package com.creed.framework.tracker.it;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** Blocked headers and cookies never leave, however they were added - even when the response commits early. */
@SpringBootTest(classes = TrackerTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "creed.tracker.start-paths=/api/blacklist",
                "creed.tracker.response-blacklist.headers=X-Secret, X-Session-Id",
                "creed.tracker.response-blacklist.cookies=a, c, JSESSIONID",
        })
class ResponseBlacklistTest {

    @LocalServerPort
    int port;

    @Test
    void blockedHeadersAndCookiesAreNotInTheResponse() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/blacklist")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("done");
        assertThat(response.headers().firstValue("X-Keep")).hasValue("k");
        // set / added / int, any case
        assertThat(response.headers().allValues("X-Secret")).isEmpty();
        // the tracker's own header (a filter after this one)
        assertThat(response.headers().allValues("X-Session-Id")).isEmpty();
        // a (addCookie), c (addHeader) and Tomcat's JSESSIONID gone; b and the tracker's sid cookie kept
        assertThat(response.headers().allValues("Set-Cookie"))
                .extracting(c -> c.substring(0, c.indexOf('=')))
                .containsExactlyInAnyOrder("b", "sid");
    }
}
