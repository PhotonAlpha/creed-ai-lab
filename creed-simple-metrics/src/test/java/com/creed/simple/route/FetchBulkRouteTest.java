package com.creed.simple.route;

import com.creed.simple.testsupport.CamelXmlRoutes;
import org.apache.camel.Exchange;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.spi.Registry;
import org.apache.camel.test.junit5.CamelTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.net.SocketTimeoutException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The two {@code fetch-*-bulk} routes of {@code camel-context.xml} with the real {@link RemoteClusterProcessor} - the
 * routes {@link FulfillmentRouteTest} mocks away. Their contract with the fulfillment multicast: a branch never
 * throws (the routes set {@code resilient=true}), it leaves {@code source} + {@code branchStatus}, and on failure
 * {@code branchError=true} with an error map as the body.
 *
 * <p>The {@code @LoadBalanced} client is replaced by a plain {@link RestClient} bound to a
 * {@link MockRestServiceServer}: the URI keeps the logical service-id, nothing resolves or connects.
 */
class FetchBulkRouteTest extends CamelTestSupport {

    private final RestClient.Builder restClient = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(restClient).build();

    @Override
    protected void bindToRegistry(Registry registry) {
        registry.bind("remoteClusterProcessor", new RemoteClusterProcessor(restClient.build()));
    }

    @Override
    protected RoutesBuilder[] createRouteBuilders() throws Exception {
        return CamelXmlRoutes.load(context, "camel-context.xml", "fetch-catalog-bulk", "fetch-order-bulk");
    }

    @Test
    void aClusterReplyBecomesTheBranchBody() {
        server.expect(requestTo("https://catalog-resource/api/catalog/bulk?fail=false"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[{\"name\":\"book\",\"stock\":10}]", MediaType.APPLICATION_JSON));

        Exchange branch = template.send("direct:fetch-catalog-bulk", e -> e.getMessage().setHeader("failCatalog", false));

        server.verify();
        assertThat(branch.getException()).isNull();
        assertThat(branch.getMessage().getHeaders())
                .containsEntry("source", "catalog")
                .containsEntry("branchStatus", 200)
                .doesNotContainKey("branchError");
        JsonNode body = branch.getMessage().getBody(JsonNode.class);
        assertThat(body.get(0).path("name").asString()).isEqualTo("book");
    }

    @Test
    void aDownstreamErrorStatusIsCapturedNotThrown() {
        // the failOrder flag is what the cluster's ?fail= fault injection keys on
        server.expect(requestTo("https://order-resource/api/order/bulk?fail=true"))
                .andRespond(withServerError());

        Exchange branch = template.send("direct:fetch-order-bulk", e -> e.getMessage().setHeader("failOrder", true));

        server.verify();
        assertThat(branch.getException()).isNull();
        assertThat(branch.getMessage().getHeaders())
                .containsEntry("source", "order")
                .containsEntry("branchError", true)
                .containsEntry("branchStatus", 500);
        assertThat(branch.getMessage().getBody(Map.class))
                .containsEntry("source", "order")
                .containsEntry("status", 500);
    }

    @Test
    void aClientErrorKeepsItsOwnStatus() {
        server.expect(requestTo("https://order-resource/api/order/bulk?fail=false"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        Exchange branch = template.send("direct:fetch-order-bulk", e -> e.getMessage().setHeader("failOrder", false));

        assertThat(branch.getException()).isNull();
        assertThat(branch.getMessage().getHeader("branchStatus")).isEqualTo(404);
        assertThat(branch.getMessage().getHeader("branchError")).isEqualTo(true);
    }

    @Test
    void aTransportFailureHasNoStatusSoItIsReportedAs503() {
        // connection refused / timeout / TLS: RestClient's ResourceAccessException
        server.expect(requestTo("https://catalog-resource/api/catalog/bulk?fail=false"))
                .andRespond(withException(new SocketTimeoutException("Read timed out")));

        Exchange branch = template.send("direct:fetch-catalog-bulk", e -> e.getMessage().setHeader("failCatalog", false));

        assertThat(branch.getException()).isNull();
        assertThat(branch.getMessage().getHeaders())
                .containsEntry("branchError", true)
                .containsEntry("branchStatus", 503);
        assertThat(branch.getMessage().getBody(Map.class))
                .containsEntry("source", "catalog")
                .hasEntrySatisfying("message", m -> assertThat((String) m).contains("Read timed out"));
    }
}
