package com.creed.simple.web.logbook;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;
import java.util.Locale;

/**
 * {@code creed.logbook.*} - this module's own Logbook tuning, on top of Logbook's {@code logbook.*} (which has no
 * content-type or response-body-by-path dimension). Named apart from Logbook's own {@code LogbookProperties}.
 *
 * @param skipPaths             Ant patterns: the request (with its body) and the response's status line and headers are
 *                              logged, the response body is neither buffered nor logged ({@link ContentAwareBodyStrategy}).
 *                              Until 2026-12-08 this dropped the whole exchange; that is {@code logbook.predicate.exclude}
 *                              now (asked for: one list, headers kept)
 * @param allowedContentTypes   case-insensitive prefixes, both directions: a request with another content type is not
 *                              audited; a response with another content type loses only its body. Empty = no gate.
 * @param bodyOnError           keep the response body only from a status on
 * @param requestCondition      the {@code requestCondition} bean (also read by {@code @ConditionalOnProperty})
 * @param strategy              the {@link ContentAwareBodyStrategy} bean (also read by {@code @ConditionalOnProperty})
 */
@ConfigurationProperties("creed.logbook")
public record CreedLogbookProperties(
        @DefaultValue List<String> skipPaths,
        @DefaultValue("application/json") List<String> allowedContentTypes,
        @DefaultValue BodyOnError bodyOnError,
        @DefaultValue Toggle requestCondition,
        @DefaultValue Toggle strategy,
        @DefaultValue SplunkRum splunkRum) {

    public CreedLogbookProperties {
        skipPaths = List.copyOf(skipPaths);
        allowedContentTypes = allowedContentTypes.stream().map(t -> t.trim().toLowerCase(Locale.ROOT)).toList();
    }

    /**
     * @param enabled       off by default: dev/test keep every response body
     * @param minimumStatus with {@code enabled}, the response body is kept only for {@code status >= minimumStatus}
     */
    public record BodyOnError(@DefaultValue("false") boolean enabled, @DefaultValue("500") int minimumStatus) {
    }

    /**
     * {@code splunk_rum_sid=} on the Logbook lines ({@link SplunkRumSidExtractor}).
     *
     * @param enabled off by default: on where the frontend runs Splunk RUM
     * @param cookie  the RUM agent's session cookie; its value is printed, {@code NA} without it
     */
    public record SplunkRum(@DefaultValue("false") boolean enabled,
                            @DefaultValue("_splunk_rum_sid") String cookie) {
    }

    /** {@code enabled} only; on by default. */
    public record Toggle(@DefaultValue("true") boolean enabled) {
    }
}
