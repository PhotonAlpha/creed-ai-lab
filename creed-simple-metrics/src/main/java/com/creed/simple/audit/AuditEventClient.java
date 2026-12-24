package com.creed.simple.audit;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;

/**
 * The two systems audit events go to: the store (creed-resource-jdbc - this module has no database) and the downstream
 * audit system. Its own small client on purpose: not Logbook's, or every audit call would be audited in the log.
 * Every method throws on a non-2xx answer.
 */
public class AuditEventClient {

    private static final ParameterizedTypeReference<List<AuditEvent>> EVENTS = new ParameterizedTypeReference<>() {
    };

    private final RestClient http;
    private final String storeUrl;
    private final URI downstreamUrl;

    public AuditEventClient(AuditEventProperties properties) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(properties.timeout()).build());
        factory.setReadTimeout(properties.timeout());
        // buffering = a Content-Length; streamed, the JDK client sends chunked requests, which not every receiver accepts
        this.http = RestClient.builder().requestFactory(new BufferingClientHttpRequestFactory(factory)).build();
        this.storeUrl = properties.storeUrl().toString();
        this.downstreamUrl = properties.sync().downstreamUrl();
    }

    /** Repeatable: the store skips an event id it knows. */
    public void store(List<AuditEvent> events) {
        post(URI.create(storeUrl + "/audit-events"), Map.of("events", events));
    }

    /** Oldest first. */
    public List<AuditEvent> pending(int limit) {
        List<AuditEvent> events = http.get().uri(storeUrl + "/audit-events/pending?limit={limit}", limit)
                .retrieve().body(EVENTS);
        return events == null ? List.of() : events;
    }

    public void markSent(List<String> eventIds) {
        post(URI.create(storeUrl + "/audit-events/sent"), Map.of("eventIds", eventIds));
    }

    /** The batch as a JSON array; any 2xx = the downstream has all of it. */
    public void sendDownstream(List<AuditEvent> events) {
        post(downstreamUrl, events);
    }

    private void post(URI uri, Object body) {
        http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
    }
}
