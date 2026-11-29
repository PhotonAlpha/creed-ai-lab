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

/** {@code creed.tracker.logbook.header-stats.enabled=false}: the lines are what they were before the plug-in. */
@SpringBootTest(classes = TrackerTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "creed.tracker.start-paths=/api/connection",
                "creed.tracker.logbook.header-stats.enabled=false",
                "logbook.filter.enabled=true",
                "logbook.format.style=splunk",
                "logging.level.creed.tracker=INFO",
        })
@ExtendWith(OutputCaptureExtension.class)
class HeaderStatsOffTest {

    @LocalServerPort
    int port;

    @Test
    void switchedOffTheInboundLinesHaveNoHeaderFigures(CapturedOutput output) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/cookies")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.body()).isEqualTo("cookies");
        assertThat(output.getOut())
                .containsPattern("sid=- direction=inbound peer=\\S+ origin=remote type=request .*/api/cookies")
                .containsPattern("sid=- direction=inbound peer=\\S+ origin=local type=response .*status=200")
                .doesNotContain("headerBytes=");
    }
}
