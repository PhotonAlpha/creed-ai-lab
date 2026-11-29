package com.creed.framework.tracker.logbook;

import org.junit.jupiter.api.Test;
import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.Origin;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TrackingSinkStampTest {

    private static HttpRequest request(Origin origin) {
        HttpRequest request = mock(HttpRequest.class);
        when(request.getOrigin()).thenReturn(origin);
        when(request.getRemote()).thenReturn("10.0.0.5");
        when(request.getHost()).thenReturn("jira.example.com");
        return request;
    }

    private static Map<String, Object> fields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("headerBytes", 274L);
        fields.put("cookies", 1);
        fields.put("note", "a \"b\" c");
        return fields;
    }

    @Test
    void plainInboundLinePrintsPluginFieldsAfterThePeer() {
        String line = TrackingSink.stamp("origin=remote type=request", request(Origin.REMOTE), "s1", fields());

        assertThat(line).isEqualTo(
                "sid=s1 direction=inbound peer=10.0.0.5 headerBytes=274 cookies=1 note=a_\"b\"_c origin=remote type=request");
    }

    @Test
    void jsonInboundLineKeepsNumbersBareAndQuotesTheRest() {
        String line = TrackingSink.stamp("{\"origin\":\"remote\"}", request(Origin.REMOTE), null, fields());

        assertThat(line).isEqualTo("{\"sid\":\"-\",\"direction\":\"inbound\",\"peer\":\"10.0.0.5\","
                + "\"headerBytes\":274,\"cookies\":1,\"note\":\"a \\\"b\\\" c\",\"origin\":\"remote\"}");
    }

    @Test
    void outboundLineNeverCarriesPluginFields() {
        assertThat(TrackingSink.stamp("origin=local type=request", request(Origin.LOCAL), "s1", fields()))
                .isEqualTo("direction=outbound peer=jira.example.com origin=local type=request");
    }

    @Test
    void withoutPluginsTheLineIsUnchanged() {
        assertThat(TrackingSink.stamp("origin=remote type=request", request(Origin.REMOTE), "s1", Map.of()))
                .isEqualTo("sid=s1 direction=inbound peer=10.0.0.5 origin=remote type=request");
    }
}
