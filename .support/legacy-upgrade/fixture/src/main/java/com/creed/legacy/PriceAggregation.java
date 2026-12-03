package com.creed.legacy;

import org.apache.camel.Exchange;
import org.apache.camel.processor.aggregate.AggregationStrategy;

/** Keeps the order body, puts the price the enrich resource returned into a header. */
public class PriceAggregation implements AggregationStrategy {

    @Override
    public Exchange aggregate(Exchange original, Exchange resource) {
        original.getIn().setHeader("price", resource.getIn().getBody(String.class));
        return original;
    }
}
