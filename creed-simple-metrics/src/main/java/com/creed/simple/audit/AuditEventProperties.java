package com.creed.simple.audit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

/** {@code creed.audit-event.*}; what each key means is in application.yml. */
@ConfigurationProperties("creed.audit-event")
public record AuditEventProperties(
        @DefaultValue Capture capture,
        @DefaultValue("http://localhost:18114/api/jdbc") URI storeUrl,
        @DefaultValue("5s") Duration timeout,
        @DefaultValue Sync sync) {

    public record Capture(
            @DefaultValue("false") boolean enabled,
            @DefaultValue({"Authorization", "Proxy-Authorization", "Cookie"}) Set<String> maskedHeaders,
            @DefaultValue("10000") int queueCapacity,
            @DefaultValue("100") int batchSize,
            @DefaultValue("1s") Duration flushInterval) {
    }

    public record Sync(
            @DefaultValue("false") boolean enabled,
            URI downstreamUrl,
            @DefaultValue("100") int batchSize,
            @DefaultValue("50") int maxBatches) {

        public Sync {
            if (enabled && (downstreamUrl == null || downstreamUrl.toString().isBlank())) {
                throw new IllegalArgumentException("creed.audit-event.sync.enabled=true needs creed.audit-event.sync.downstream-url");
            }
        }
    }
}
