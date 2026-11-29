package com.creed.framework.tracker.it;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.zalando.logbook.spring.LogbookClientHttpRequestInterceptor;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SpringBootApplication
public class TrackerTestApplication {

    @RestController
    static class JourneyController {

        private final LogbookClientHttpRequestInterceptor logbook;

        JourneyController(LogbookClientHttpRequestInterceptor logbook) {
            this.logbook = logbook;
        }

        @PostMapping("/api/connection")
        String connection() {
            return "connected";
        }

        @GetMapping("/api/echo")
        String echo() {
            return "echo";
        }

        /** An outbound call made on another thread, the way veracode's Concurrently makes the Jira searches - no context taken along. */
        @GetMapping("/api/journey")
        String journey(HttpServletRequest request) throws Exception {
            String base = request.getScheme() + "://localhost:" + request.getLocalPort();
            RestClient client = RestClient.builder().baseUrl(base).requestInterceptor(logbook).build();
            Callable<String> call = () -> client.get().uri("/api/echo").retrieve().body(String.class);
            try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
                return "journey:" + threads.submit(call).get();
            }
        }

        @GetMapping("/api/cookies")
        String cookies(HttpServletResponse response) {
            response.addCookie(new jakarta.servlet.http.Cookie("a", "1"));
            response.addCookie(new jakarta.servlet.http.Cookie("b", "2"));
            return "cookies";
        }

        /** Blocked and allowed headers / cookies every way they can be added, then committed before the filter's after-code. */
        @GetMapping("/api/blacklist")
        void blacklist(HttpServletRequest request, HttpServletResponse response) throws java.io.IOException {
            response.setHeader("X-Secret", "s");
            response.addHeader("x-secret", "s2");
            response.setIntHeader("X-Secret", 1);
            response.setHeader("X-Keep", "k");
            response.addCookie(new jakarta.servlet.http.Cookie("a", "1"));
            response.addHeader("Set-Cookie", "b=2; Path=/");
            response.addHeader("Set-Cookie", "c=3; Path=/");
            request.getSession(true);                       // Tomcat adds JSESSIONID past every wrapper
            response.flushBuffer();                         // committed: nothing can be removed after this
            response.getWriter().write("done");
        }

        @GetMapping("/api/big-header")
        String bigHeader(HttpServletResponse response) {
            response.setHeader("X-Big", "b".repeat(10_000));
            return "big";
        }
    }
}
