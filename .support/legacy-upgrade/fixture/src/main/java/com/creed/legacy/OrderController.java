package com.creed.legacy;

import org.apache.camel.ProducerTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderController {

    private final ProducerTemplate producer;

    public OrderController(ProducerTemplate producer) {
        this.producer = producer;
    }

    @GetMapping("/orders/{id}")
    public String order(@PathVariable String id) {
        return producer.requestBodyAndHeader("direct:order", null, "orderId", id, String.class);
    }
}
