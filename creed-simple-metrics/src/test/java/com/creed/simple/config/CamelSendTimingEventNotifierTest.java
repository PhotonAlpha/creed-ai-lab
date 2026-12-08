package com.creed.simple.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.camel.CamelContext;
import org.apache.camel.component.http.HttpComponent;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which sends {@link CamelSendTimingEventNotifier} counts: camel-http endpoints whose target is https, nothing else. */
class CamelSendTimingEventNotifierTest {

    private CamelContext context;

    @BeforeEach
    void start() {
        context = new DefaultCamelContext();
        // a named pool component, as CamelConfig registers them: its URIs are "catalog-bulk:https://..."
        context.addComponent("catalog-bulk", new HttpComponent());
        context.start();
    }

    @AfterEach
    void stop() {
        context.stop();
    }

    @Test
    void httpsTargetsAreCountedWhateverTheComponentName() {
        assertThat(CamelSendTimingEventNotifier.isHttps(context.getEndpoint("https://catalog-resource/api/catalog/items")))
                .isTrue();
        assertThat(CamelSendTimingEventNotifier.isHttps(
                context.getEndpoint("catalog-bulk:https://catalog-resource/api/catalog/bulk"))).isTrue();
    }

    @Test
    void plainHttpAndInJvmEndpointsAreNot() {
        assertThat(CamelSendTimingEventNotifier.isHttps(context.getEndpoint("http://catalog-resource/api"))).isFalse();
        assertThat(CamelSendTimingEventNotifier.isHttps(context.getEndpoint("direct:fetch-catalog"))).isFalse();
        assertThat(CamelSendTimingEventNotifier.isHttps(context.getEndpoint("log:x"))).isFalse();
    }
}
