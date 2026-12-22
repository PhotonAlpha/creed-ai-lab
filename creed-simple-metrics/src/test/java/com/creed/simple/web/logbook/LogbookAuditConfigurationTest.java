package com.creed.simple.web.logbook;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.Strategy;

import java.util.List;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Unit tests for {@link LogbookAuditConfiguration}: the {@code requestCondition} gate (skip-path patterns
 * plus content-type allow-list, with bodyless requests always passing) and the {@code logbookStrategy}
 * factory producing a {@link ContentAwareBodyStrategy}.
 */
class LogbookAuditConfigurationTest {

    private final LogbookAuditConfiguration config = new LogbookAuditConfiguration();

    private static CreedLogbookProperties properties(List<String> skipPaths, List<String> allowedContentTypes) {
        return new CreedLogbookProperties(skipPaths, allowedContentTypes,
                new CreedLogbookProperties.BodyOnError(false, 500), new CreedLogbookProperties.Toggle(true),
                new CreedLogbookProperties.Toggle(true), new CreedLogbookProperties.SplunkRum(false, "a"));
    }

    private static HttpRequest request(String path, String contentType) {
        HttpRequest request = mock(HttpRequest.class);
        lenient().when(request.getPath()).thenReturn(path);
        lenient().when(request.getContentType()).thenReturn(contentType);
        return request;
    }

    // ---------------------------------------------------------------- requestCondition

    @Test
    void skipPathsStillAuditTheRequestTheyOnlyDropTheResponseBody() {
        Predicate<HttpRequest> condition =
                config.requestCondition(properties(List.of("/camel/bulk/**"), List.of("application/json")));
        assertThat(condition.test(request("/camel/bulk/feed", "application/json"))).isTrue();
    }

    @Test
    void allowedContentTypeIsAudited() {
        Predicate<HttpRequest> condition =
                config.requestCondition(properties(List.of(), List.of("application/json")));
        assertThat(condition.test(request("/camel/orders", "application/json"))).isTrue();
    }

    @Test
    void bodylessRequestAlwaysPassesTheContentGate() {
        Predicate<HttpRequest> condition =
                config.requestCondition(properties(List.of(), List.of("application/json")));
        assertThat(condition.test(request("/camel/orders", null))).isTrue();
    }

    @Test
    void disallowedContentTypeIsNotAudited() {
        Predicate<HttpRequest> condition =
                config.requestCondition(properties(List.of(), List.of("application/json")));
        assertThat(condition.test(request("/camel/orders", "text/html"))).isFalse();
    }

    @Test
    void emptyAllowListDisablesTheContentGate() {
        Predicate<HttpRequest> condition = config.requestCondition(properties(List.of(), List.of()));
        assertThat(condition.test(request("/camel/orders", "text/html"))).isTrue();
    }

    @Test
    void contentTypeMatchIsCaseInsensitive() {
        Predicate<HttpRequest> condition =
                config.requestCondition(properties(List.of(), List.of("application/json")));
        assertThat(condition.test(request("/camel/orders", "APPLICATION/JSON; charset=UTF-8"))).isTrue();
    }

    // ---------------------------------------------------------------- logbookStrategy

    @Test
    void logbookStrategyProducesAContentAwareBodyStrategy() {
        Strategy strategy = config.logbookStrategy(properties(List.of(), List.of("application/json")));
        assertThat(strategy).isInstanceOf(ContentAwareBodyStrategy.class);
    }

    // ---------------------------------------------------------------- binding

    @Test
    void defaultsWhenNothingIsConfigured() {
        new ApplicationContextRunner()
                .withUserConfiguration(LogbookAuditConfiguration.class)
                .run(context -> {
                    CreedLogbookProperties p = context.getBean(CreedLogbookProperties.class);
                    assertThat(p.skipPaths()).isEmpty();
                    assertThat(p.allowedContentTypes()).containsExactly("application/json");
                    assertThat(p.bodyOnError().enabled()).isFalse();
                    assertThat(p.bodyOnError().minimumStatus()).isEqualTo(500);
                    assertThat(p.requestCondition().enabled()).isTrue();
                    assertThat(p.strategy().enabled()).isTrue();
                    assertThat(context).hasBean("requestCondition").hasBean("logbookStrategy");
                });
    }

    @Test
    void bindsTheCreedLogbookBlock() {
        new ApplicationContextRunner()
                .withUserConfiguration(LogbookAuditConfiguration.class)
                .withPropertyValues("creed.logbook.skip-paths=/simple/camel/api/bulk/**,/api/catalog/export",
                        "creed.logbook.allowed-content-types=Application/JSON,text/plain",
                        "creed.logbook.body-on-error.enabled=true",
                        "creed.logbook.body-on-error.minimum-status=400")
                .run(context -> {
                    CreedLogbookProperties p = context.getBean(CreedLogbookProperties.class);
                    assertThat(p.skipPaths()).containsExactly("/simple/camel/api/bulk/**", "/api/catalog/export");
                    assertThat(p.allowedContentTypes()).as("lower-cased").containsExactly("application/json", "text/plain");
                    assertThat(p.bodyOnError().enabled()).isTrue();
                    assertThat(p.bodyOnError().minimumStatus()).isEqualTo(400);
                });
    }

    @Test
    void theSwitchesStillRemoveTheBeans() {
        new ApplicationContextRunner()
                .withUserConfiguration(LogbookAuditConfiguration.class)
                .withPropertyValues("creed.logbook.request-condition.enabled=false", "creed.logbook.strategy.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean("requestCondition").doesNotHaveBean("logbookStrategy"));
    }
}
