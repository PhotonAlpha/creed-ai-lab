package com.creed.legacy;

import org.apache.camel.EndpointInject;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.test.spring.CamelSpringBootRunner;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import static org.junit.Assert.assertTrue;

@RunWith(CamelSpringBootRunner.class)
@SpringBootTest
// Camel 4's servlet keeps every running context's REST consumers in one JVM-wide registry: a cached context left
// running here makes RestBindingTest's servlet fail with "Duplicate request path for servlet:/greet/..."
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class OrderRouteTest {

    @Autowired
    private ProducerTemplate producer;

    @Autowired
    private AuditService audit;

    @EndpointInject(uri = "mock:audit")
    private MockEndpoint auditEndpoint;

    @EndpointInject(uri = "mock:a")
    private MockEndpoint a;

    @EndpointInject(uri = "mock:b")
    private MockEndpoint b;

    @EndpointInject(uri = "mock:event")
    private MockEndpoint event;

    @Test
    public void orderIsEnrichedWithThePrice() throws Exception {
        auditEndpoint.expectedHeaderReceived("price", "42");

        String body = producer.requestBodyAndHeader("direct:order", null, "orderId", "A1", String.class);

        assertTrue(body, body.contains("\"orderId\":\"A1\""));
        auditEndpoint.assertIsSatisfied();
        assertTrue(audit.isReady());
    }

    @Test
    public void fanoutRoundRobinsAndSendsTheEvent() throws Exception {
        a.expectedMessageCount(1);
        b.expectedMessageCount(1);
        event.expectedMessageCount(2);
        event.allMessages().header("lane").isEqualTo("fanout"); // <setHeader headerName=...> (Camel 3: name=)

        producer.sendBody("direct:fanout", "x");
        producer.sendBody("direct:fanout", "y");

        MockEndpoint.assertIsSatisfied(a, b, event);
    }
}
