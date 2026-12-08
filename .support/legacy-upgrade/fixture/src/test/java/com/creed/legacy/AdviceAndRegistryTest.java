package com.creed.legacy;

import org.apache.camel.CamelContext;
import org.apache.camel.builder.AdviceWithRouteBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.impl.SimpleRegistry;
import org.apache.camel.model.RouteDefinition;
import org.apache.camel.test.junit4.CamelTestSupport;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** Camel 2 test APIs Camel 3 changed: RouteDefinition.adviceWith / getInputs(), SimpleRegistry as a HashMap. */
public class AdviceAndRegistryTest extends CamelTestSupport {

    @Override
    public boolean isUseAdviceWith() {
        return true;
    }

    @Override
    protected RouteBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:in").routeId("in").setBody(constant("real")).to("mock:out");
            }
        };
    }

    @Test
    public void adviceAddsAnEndpointToTheRoute() throws Exception {
        RouteDefinition route = context.getRouteDefinition("in");
        assertEquals("direct:in", route.getInputs().get(0).getUri());
        route.adviceWith(context, new AdviceWithRouteBuilder() {
            @Override
            public void configure() {
                weaveAddLast().to("mock:advised");
            }
        });
        context.start();
        getMockEndpoint("mock:advised").expectedBodiesReceived("real");

        template.sendBody("direct:in", "x");

        assertMockEndpointsSatisfied();
    }

    @Test
    public void simpleRegistryBindsByName() throws Exception {
        SimpleRegistry registry = new SimpleRegistry();
        registry.put("greeting", "hello");
        registry.put("answer", 42);
        CamelContext other = new DefaultCamelContext(registry);

        assertEquals("hello", other.getRegistry().lookupByName("greeting"));
        assertEquals(42, other.getRegistry().lookupByName("answer"));
    }
}
