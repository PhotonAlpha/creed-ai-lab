package com.creed.simple.web.config;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link MvcForwardFilterConfiguration} on a real Tomcat, a stand-in for Camel's servlet at {@code /*}. */
class MvcForwardFilterTest {

    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        app = new SpringApplicationBuilder(App.class).web(WebApplicationType.SERVLET).run(
                "--spring.config.location=optional:classpath:/none/", "--spring.main.banner-mode=off",
                "--spring.cloud.bootstrap.enabled=false", "--spring.cloud.config.enabled=false",
                "--server.port=0", "--server.servlet.context-path=/simple", "--camel.servlet.mapping.context-path=/*");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void mvcPathsReachTheDispatcherServlet() throws Exception {
        assertThat(get("/admin/x").body()).isEqualTo("mvc");
    }

    @Test
    void everythingElseStaysWithCamel() throws Exception {
        assertThat(get("/api/x").body()).isEqualTo("camel");
        assertThat(get("/adminx").body()).isEqualTo("camel");
    }

    /** A filter that buffers the body and writes it after the chain (Logbook, audit) must not lose it to the forward. */
    @Test
    void aBufferingFilterOutsideStillWritesTheBody() throws Exception {
        HttpResponse<String> response = get("/admin/x?buffer");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("mvc");
        assertThat(response.headers().firstValue("X-Buffered")).as("the filter ran").contains("true");
    }

    @Test
    void anAsyncResultComesBackToMvc() throws Exception {
        assertThat(get("/admin/async").body()).isEqualTo("async");
    }

    @Test
    void errorsOfBothSidesGetBootsErrorBody() throws Exception {
        HttpResponse<String> mvc = get("/admin/none");
        assertThat(mvc.statusCode()).isEqualTo(404);
        assertThat(mvc.body()).contains("\"path\":\"/simple/admin/none\"");
        HttpResponse<String> camel = get("/api/none");
        assertThat(camel.statusCode()).isEqualTo(404);
        assertThat(camel.body()).contains("\"path\":\"/simple/api/none\"");
    }

    private static HttpResponse<String> get(String path) throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/simple" + path)).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Configuration(proxyBeanMethods = false)
    @Import({MvcForwardFilterConfiguration.class, Mvc.class})
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class, JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class})
    static class App {

        @Bean
        ServletRegistrationBean<HttpServlet> camelServlet() {
            ServletRegistrationBean<HttpServlet> registration = new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    if (req.getRequestURI().endsWith("/none")) {
                        resp.sendError(404);
                    } else {
                        resp.getWriter().print("camel");
                    }
                }
            }, "/*");
            registration.setName("CamelServlet");
            return registration;
        }

        /** Named and ordered like Logbook's own registration: it must still run before the MVC filter. */
        @Bean
        FilterRegistrationBean<Filter> logbookFilter() {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>((request, response, chain) -> {
                if (!"buffer".equals(((HttpServletRequest) request).getQueryString())) {
                    chain.doFilter(request, response);
                    return;
                }
                ContentCachingResponseWrapper buffered = new ContentCachingResponseWrapper((HttpServletResponse) response);
                chain.doFilter(request, buffered);
                buffered.setHeader("X-Buffered", "true");
                buffered.copyBodyToResponse();
            });
            registration.setOrder(Ordered.LOWEST_PRECEDENCE);
            return registration;
        }
    }

    @RestController
    static class Mvc {

        @GetMapping("/admin/x")
        String x() {
            return "mvc";
        }

        @GetMapping("/admin/async")
        Callable<String> async() {
            return () -> "async";
        }
    }
}
