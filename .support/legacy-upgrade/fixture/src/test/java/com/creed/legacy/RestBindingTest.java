package com.creed.legacy;

import org.apache.camel.test.spring.CamelSpringBootRunner;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Real HTTP through Tomcat and the Camel servlet. Plain HttpURLConnection and local.server.port: TestRestTemplate and
 * {@code @LocalServerPort} move between the Boot versions this fixture is upgraded across.
 *
 * <p>{@code @DirtiesContext}: Camel registers its servlet by name JVM-wide, so two cached contexts with a running web
 * server cannot coexist.
 */
@RunWith(CamelSpringBootRunner.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class RestBindingTest {

    @Value("${local.server.port}")
    private int port;

    @Test
    public void replyIsMarshalledUnderTheConfiguredServletPath() throws Exception {
        HttpURLConnection http = get("/rest/greet/ann");

        assertEquals(200, http.getResponseCode());
        String body = read(http.getInputStream());
        assertTrue(body, body.contains("\"hello\":\"ann\""));
        assertTrue(body, body.contains("\"servletPath\":\"/rest/*\""));
    }

    @Test
    public void errorBodyThatIsAlreadyJsonIsNotEncodedAgain() throws Exception {
        HttpURLConnection http = get("/rest/greet/boom");

        assertEquals(400, http.getResponseCode());
        assertEquals("{\"code\":\"BAD_NAME\"}", read(http.getErrorStream()));
    }

    private HttpURLConnection get(String path) throws IOException {
        HttpURLConnection http = (HttpURLConnection) new URL("http://localhost:" + port + path).openConnection();
        http.setRequestProperty("Accept", "application/json");
        return http;
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) > 0; ) {
            out.write(buffer, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
