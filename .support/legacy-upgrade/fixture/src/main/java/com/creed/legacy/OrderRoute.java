package com.creed.legacy;

import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.http4.HttpOperationFailedException;
import org.springframework.stereotype.Component;

/** Java DSL routes: an http4 endpoint, an enrich with a Camel 2 AggregationStrategy, a moved exception type. */
@Component
public class OrderRoute extends RouteBuilder {

    @Override
    public void configure() {
        onException(HttpOperationFailedException.class)
                .handled(true)
                .setBody(constant("downstream failed"));

        from("direct:order").routeId("order")
                .process(new OrderEnricher())
                .enrich("direct:price", new PriceAggregation())
                .to("mock:audit");

        from("direct:price").routeId("price")
                .setBody(constant("42"));

        // never called by the tests: the endpoint URI is what the upgrade has to rewrite
        from("direct:remote").routeId("remote")
                .to("http4://{{downstream.host}}/api/price?bridgeEndpoint=true");
    }
}
