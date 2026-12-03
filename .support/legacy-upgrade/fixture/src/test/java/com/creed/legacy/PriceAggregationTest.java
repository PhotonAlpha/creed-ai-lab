package com.creed.legacy;

import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.junit4.CamelTestSupport;
import org.junit.Test;

/** Plain CamelTestSupport (JUnit 4), no Spring. */
public class PriceAggregationTest extends CamelTestSupport {

    @Override
    protected RouteBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:start").enrich("direct:price", new PriceAggregation()).to("mock:result");
                from("direct:price").setBody(constant("7"));
            }
        };
    }

    @Test
    public void priceHeaderIsSetAndBodyKept() throws Exception {
        MockEndpoint result = getMockEndpoint("mock:result");
        result.expectedBodiesReceived("order");
        result.expectedHeaderReceived("price", "7");

        template.sendBody("direct:start", "order");

        assertMockEndpointsSatisfied();
    }
}
