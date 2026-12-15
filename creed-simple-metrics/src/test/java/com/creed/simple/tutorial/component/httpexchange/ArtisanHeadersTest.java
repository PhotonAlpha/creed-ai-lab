package com.creed.simple.tutorial.component.httpexchange;

import com.creed.simple.tutorial.client.ArtisanClient;
import com.creed.simple.tutorial.client.ArtisanHeaders;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.service.invoker.HttpRequestValues;

import java.lang.reflect.Method;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The per-request header policy of {@link ArtisanClient}: read from the Camel Exchange the component
 * publishes in {@link HttpExchangeContext} (hence this package), or nothing outside a component call;
 * the caller's Bearer token for {@code @RelayBearerToken} methods only.
 */
class ArtisanHeadersTest {

    private static final Method LIST_USER = methodNamed("listUser");
    private static final Method CREATE_USER = methodNamed("createUser");

    private static Method methodNamed(String name) {
        for (Method m : ArtisanClient.class.getMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new IllegalArgumentException(name);
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    /** What Boot's RequestContextFilter does for every inbound servlet request. */
    private static void inboundRequest(String authorization) {
        MockHttpServletRequest inbound = new MockHttpServletRequest("POST", "/simple/camel/api/v1/orders/accounts");
        if (authorization != null) {
            inbound.addHeader(HttpHeaders.AUTHORIZATION, authorization);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(inbound));
    }

    /** The headers the proxy would send for {@code method}, inside a component call when exchange != null. */
    private static HttpHeaders sentHeaders(Method method, Exchange exchange) throws Exception {
        HttpRequestValues.Builder values = HttpRequestValues.builder();
        Runnable call = () -> new ArtisanHeaders().process(method, new MethodParameter[0], new Object[0], values);
        if (exchange == null) {
            call.run();
        } else {
            HttpExchangeContext.callWith(exchange, () -> {
                call.run();
                return null;
            });
        }
        return values.build().getHeaders();
    }

    private static Exchange exchange(Map<String, ?> body) {
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        exchange.getIn().setBody(body);
        return exchange;
    }

    @Test
    void addsTraceIdAndTheChannelOfTheOrder() throws Exception {
        Exchange exchange = exchange(Map.of("channel", "APP"));

        HttpHeaders headers = sentHeaders(CREATE_USER, exchange);
        assertThat(headers.getFirst("X-Trace-Id")).isEqualTo(exchange.getExchangeId());
        assertThat(headers.getFirst("X-Channel")).isEqualTo("APP");
    }

    @Test
    void anExplicitChannelHeaderWinsAndWebIsTheDefault() throws Exception {
        Exchange explicit = exchange(Map.of("channel", "APP"));
        explicit.getIn().setHeader("X-Channel", "BRANCH");
        assertThat(sentHeaders(CREATE_USER, explicit).getFirst("X-Channel")).isEqualTo("BRANCH");

        assertThat(sentHeaders(CREATE_USER, exchange(Map.of())).getFirst("X-Channel")).isEqualTo("WEB");
    }

    @Test
    void outsideTheComponentNothingIsAdded() throws Exception {
        HttpHeaders headers = sentHeaders(CREATE_USER, null);
        assertThat(headers.containsHeader("X-Trace-Id")).isFalse();
        assertThat(headers.containsHeader("X-Channel")).isFalse();
    }

    @Test
    void listUserRelaysTheInboundBearerToken() throws Exception {
        inboundRequest("Bearer abc.def.ghi");

        HttpHeaders headers = sentHeaders(LIST_USER, exchange(Map.of()));
        assertThat(headers.getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer abc.def.ghi");
        assertThat(headers.getFirst("X-Channel")).isEqualTo("WEB");
    }

    @Test
    void methodsWithoutTheMarkerNeverGetTheToken() throws Exception {
        inboundRequest("Bearer abc.def.ghi");

        assertThat(sentHeaders(CREATE_USER, exchange(Map.of())).containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();
        assertThat(sentHeaders(methodNamed("getUser"), exchange(Map.of())).containsHeader(HttpHeaders.AUTHORIZATION))
                .isFalse();
    }

    @Test
    void neverRelaysOtherSchemesOrAMissingHeader() throws Exception {
        inboundRequest("Basic dXNlcjpwYXNz");
        assertThat(sentHeaders(LIST_USER, exchange(Map.of())).containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();

        inboundRequest(null);
        assertThat(sentHeaders(LIST_USER, exchange(Map.of())).containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();
    }

    @Test
    void offTheRequestThreadNoTokenIsSent() throws Exception {
        // no RequestContextHolder binding = a pool thread, a scheduler, a unit test
        assertThat(sentHeaders(LIST_USER, null).containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();
    }

    /** Wired as HttpServiceClientConfig does: the proxy runs the processor and the token reaches the wire. */
    @Test
    void theProxyFactorySendsTheTokenForListUserOnly() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ArtisanClient client = HttpServiceProxyFactory
                .builderFor(RestClientAdapter.create(builder.build()))
                .embeddedValueResolver(value -> value
                        .replace("${creed.tutorial.remote.base-url}", "https://remote")
                        .replace("${spring.application.name}", "simple"))
                .httpRequestValuesProcessor(new ArtisanHeaders())
                .build()
                .createClient(ArtisanClient.class);
        inboundRequest("Bearer abc.def.ghi");

        server.expect(requestTo("https://remote/mock/artisan/list")).andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer abc.def.ghi"))
                .andExpect(header("X-Client-Id", "simple"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://remote/mock/artisan/detail"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        client.listUser("{}", Map.of());
        client.getUser("{}");
        server.verify();
    }
}
