package com.creed.framework.tracker.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The whole journey on a real Tomcat: the cookie, the inbound / outbound Logbook lines under one sid, and what is left
 * of a request whose response headers are over Tomcat's 8KB.
 */
@SpringBootTest(classes = TrackerTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "creed.tracker.start-paths=/api/connection",
                "logbook.filter.enabled=true",
                "logbook.format.style=splunk",
                "logging.level.creed.tracker=INFO",
                // as veracode does: the sink sees these masked, the header figures must not
                "logbook.obfuscate.headers=Cookie,Set-Cookie",
        })
@ExtendWith(OutputCaptureExtension.class)
class TrackerJourneyTest {

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String sid) throws Exception {
        return sendCookies(method, path, sid == null ? null : "sid=" + sid);
    }

    private HttpResponse<String> sendCookies(String method, String path, String sid, String... more) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (sid != null) {
            builder.header("Cookie", String.join("; ", java.util.stream.Stream.concat(
                    java.util.stream.Stream.of(sid), java.util.Arrays.stream(more)).toList()));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String connect() throws Exception {
        HttpResponse<String> response = send("POST", "/api/connection", null);
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie).contains("SameSite=Lax", "HttpOnly", "Path=/");
        return cookie.substring("sid=".length(), cookie.indexOf(';'));
    }

    @Test
    void everyRequestOfTheJourneyIsLoggedUnderItsSidAndDirection(CapturedOutput output) throws Exception {
        String sid = connect();

        HttpResponse<String> journey = send("GET", "/api/journey", sid);

        assertThat(journey.body()).isEqualTo("journey:echo");
        String inboundJourney = "sid=" + sid + " direction=inbound peer=";
        String outboundEcho = "direction=outbound peer=localhost ";
        assertThat(output.getOut())
                .containsPattern("sid=" + sid + " journey started at POST /api/connection \\(previous sid=-, from=random\\)")
                // the inbound request and response of /api/journey (Logbook flips origin= on a response: direction= does not) ...
                .containsPattern(inboundJourney + "\\S+ headerBytes=\\d+ headerCount=\\d+ cookies=1 origin=remote type=request .*uri=http://localhost:" + port + "/api/journey")
                .containsPattern(inboundJourney + "\\S+ headerBytes=\\d+ headerCount=\\d+ cookies=0 origin=local type=response .*status=200")
                // ... the call it made on a virtual thread, outbound: no sid - the application's own work, found by traceId ...
                .containsPattern("(?m)^.* " + outboundEcho + "origin=local type=request .*uri=http://localhost:" + port + "/api/echo")
                .containsPattern("(?m)^.* " + outboundEcho + "origin=remote type=response .*status=200")
                .doesNotContainPattern("sid=\\S+ direction=outbound")
                // ... and that call arriving, inbound - it carried no cookie, so it is outside the journey
                .containsPattern("sid=- direction=inbound peer=\\S+ headerBytes=\\d+ headerCount=\\d+ cookies=0 origin=remote type=request .*/api/echo")
                .contains("creed.tracker.http.inbound", "creed.tracker.http.outbound");
    }

    @Test
    void inboundLinesCarryTheRawHeaderSizeAndCookieCountThoughLogbookMasksThem(CapturedOutput output) throws Exception {
        String sid = connect();

        // three cookies, one of them 3000 bytes - Logbook prints the Cookie header as XXX
        sendCookies("GET", "/api/cookies", "sid=" + sid, "theme=dark", "big=" + "c".repeat(3000));

        String out = output.getOut();
        java.util.regex.Matcher request = java.util.regex.Pattern.compile("sid=" + sid
                + " direction=inbound peer=\\S+ headerBytes=(\\d+) headerCount=\\d+ cookies=3 origin=remote type=request .*/api/cookies").matcher(out);
        assertThat(request.find()).as("request line with headerBytes / cookies=3").isTrue();
        assertThat(Long.parseLong(request.group(1))).isGreaterThan(3000);
        // the response: two Set-Cookie headers, under 1KB
        java.util.regex.Matcher response = java.util.regex.Pattern.compile("sid=" + sid
                + " direction=inbound peer=\\S+ headerBytes=(\\d+) headerCount=\\d+ cookies=2 origin=local type=response .*status=200").matcher(out);
        assertThat(response.find()).as("response line with headerBytes / cookies=2").isTrue();
        assertThat(Long.parseLong(response.group(1))).isBetween(128L, 1024L);
        assertThat(out)
                .doesNotContain("c".repeat(3000))
                // outbound lines have no servlet exchange: no figures
                .doesNotContainPattern("direction=outbound peer=\\S+ headerBytes=");
    }

    @Test
    void aResponseWithHeadersOverEightKilobytesStillLeavesItsRequestInTheLog(CapturedOutput output) throws Exception {
        String sid = connect();

        HttpResponse<String> big = send("GET", "/api/big-header", sid);

        // Tomcat refuses the headers when it commits the response and answers 500 without them
        assertThat(big.statusCode()).isEqualTo(500);
        assertThat(big.headers().firstValue("X-Big")).isEmpty();
        assertThat(output.getOut())
                // the request was logged before the application ran ...
                .containsPattern("sid=" + sid + " direction=inbound peer=\\S+ headerBytes=\\d+ headerCount=\\d+ cookies=1 origin=remote type=request .*/api/big-header")
                // ... and the tracker names what the 500 hides
                .containsPattern("WARN .*sid=" + sid + " GET /api/big-header response headers ~\\d+ bytes exceed 8192 bytes"
                        + " .*instead of status 200; largest headers: X-Big=10")
                ;
    }

    @Test
    void underSplunkRumTheJourneyIsTheRumSession(CapturedOutput output) throws Exception {
        String rumId = "4f2a9c3e8b1d4e6fa0c2b7d9e1f3a5c7";
        String rum = com.creed.framework.tracker.TrackerFilterTest.rumCookie(rumId, System.currentTimeMillis() + 600_000);

        // a real Tomcat parses the SDK's %-encoded JSON cookie value (RFC 6265 processor)
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/connection"))
                .header("Cookie", "_splunk_rum_sid=" + rum)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.headers().firstValue("Set-Cookie").orElseThrow()).startsWith("sid=" + rumId + ";");
        assertThat(output.getOut()).contains("sid=" + rumId + " journey started at POST /api/connection (previous sid=-, from=rum)");
    }
}
