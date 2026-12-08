package com.creed.legacy;

import org.apache.camel.Exchange;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.rest.RestBindingMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST DSL on the Camel servlet with JSON binding. Upgrade traps: the servlet mapping key (also read here through
 * {@code @Value}) is renamed in Camel 3, and an error body that is already JSON must not be marshalled again.
 */
@Component
public class GreetingRestRoute extends RouteBuilder {

    @Value("${camel.component.servlet.mapping.context-path}")
    private String servletPath;

    @Override
    public void configure() {
        restConfiguration().component("servlet").bindingMode(RestBindingMode.json);

        rest("/greet").get("/{name}").to("direct:greet");

        from("direct:greet").routeId("greet")
                .choice()
                    .when(header("name").isEqualTo("boom"))
                        .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(400))
                        .setHeader(Exchange.CONTENT_TYPE, constant("application/json"))
                        .setBody(constant("{\"code\":\"BAD_NAME\"}"))
                    .otherwise()
                        .process(exchange -> {
                            Map<String, Object> reply = new LinkedHashMap<>();
                            reply.put("hello", exchange.getIn().getHeader("name"));
                            reply.put("servletPath", servletPath);
                            exchange.getIn().setBody(reply);
                        })
                .end();
    }
}
