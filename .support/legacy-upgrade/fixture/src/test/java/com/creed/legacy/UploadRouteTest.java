package com.creed.legacy;

import org.apache.camel.builder.DeadLetterChannelBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.processor.RedeliveryPolicy;
import org.apache.camel.test.junit4.CamelTestSupport;
import org.junit.Test;

/** An attachment added in one processor is read in the next; errors go to a dead letter without redelivery. */
public class UploadRouteTest extends CamelTestSupport {

    @Override
    protected RouteBuilder createRouteBuilder() {
        return new RouteBuilder() {
            @Override
            public void configure() {
                DeadLetterChannelBuilder deadLetter = new DeadLetterChannelBuilder("mock:dead");
                deadLetter.setRedeliveryPolicy(new RedeliveryPolicy().disableRedelivery());
                errorHandler(deadLetter);
                from("direct:upload")
                        .process(new UploadProcessors.AttachFile())
                        .process(new UploadProcessors.ReadFile())
                        .to("mock:result");
            }
        };
    }

    @Test
    public void attachmentSurvivesToTheNextProcessor() throws Exception {
        MockEndpoint result = getMockEndpoint("mock:result");
        result.expectedBodiesReceived("file.txt:hello:1");
        getMockEndpoint("mock:dead").expectedMessageCount(0);

        template.sendBody("direct:upload", "hello");

        assertMockEndpointsSatisfied();
    }
}
