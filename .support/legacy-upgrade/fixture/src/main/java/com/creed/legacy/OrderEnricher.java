package com.creed.legacy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.util.ExchangeHelper;

import java.util.LinkedHashMap;
import java.util.Map;

/** Camel 2 habits: ExchangeHelper from org.apache.camel.util, the OUT message, a checked Jackson 2 exception. */
public class OrderEnricher implements Processor {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public void process(Exchange exchange) throws Exception {
        String orderId = ExchangeHelper.getMandatoryHeader(exchange, "orderId", String.class);
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("orderId", orderId);
        order.put("status", "NEW");
        exchange.getOut().setHeaders(exchange.getIn().getHeaders());
        exchange.getOut().setBody(toJson(order));
    }

    static String toJson(Map<String, Object> order) {
        try {
            return MAPPER.writeValueAsString(order);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize " + order, e);
        }
    }
}
