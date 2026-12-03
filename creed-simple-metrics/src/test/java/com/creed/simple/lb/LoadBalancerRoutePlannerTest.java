package com.creed.simple.lb;

import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.client.loadbalancer.Request;
import org.springframework.cloud.client.loadbalancer.RequestDataContext;
import org.springframework.http.HttpMethod;

import org.springframework.util.MultiValueMap;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link LoadBalancerRoutePlanner}: the service-id → LoadBalancer resolution path, the
 * refusal of any host that is not a registered service-id (no DNS fall-through), case-insensitive
 * service-id matching, the "no alive instance" failure, the TLS-layering of the resolved route (the
 * {@code secure} flag that plain {@code HttpRoute(HttpHost)} would default to false) following the instance,
 * and the {@link RequestDataContext} the three-arg overload hands to
 * {@code choose(...)}.
 */
@ExtendWith(MockitoExtension.class)
class LoadBalancerRoutePlannerTest {

    @Mock
    private LoadBalancerClient loadBalancer;
    @Mock
    private DiscoveryClient discoveryClient;
    @InjectMocks
    private LoadBalancerRoutePlanner planner;

    private static ServiceInstance instance(boolean secure) {
        return new DefaultServiceInstance("catalog-1", "catalog-resource", "localhost", 8081, secure);
    }

    private static BasicClassicHttpRequest request(String cookieHeader) {
        BasicClassicHttpRequest request = new BasicClassicHttpRequest("GET",
                new HttpHost("https", "catalog-resource", -1), "/api/catalog/items");
        if (cookieHeader != null) {
            request.addHeader("Cookie", cookieHeader);
        }
        return request;
    }

    @Test
    void unknownHostIsRefusedInsteadOfGoingToDns() {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        // a typo'd service-id: must not be resolved through DNS and connected with the mTLS client cert
        HttpHost target = new HttpHost("https", "catalog-resorce", -1);

        assertThatThrownBy(() -> planner.determineRoute(target, HttpClientContext.create()))
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("catalog-resorce")
                .hasMessageContaining("not a registered service-id");
        verifyNoInteractions(loadBalancer);
    }

    @Test
    void serviceIdIsMatchedCaseInsensitivelyAndChosenByItsRegistrySpelling() throws Exception {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose("catalog-resource")).thenReturn(instance(true));

        HttpRoute route = planner.determineRoute(new HttpHost("https", "Catalog-Resource", -1), null);

        assertThat(route.getTargetHost()).isEqualTo(new HttpHost("https", "localhost", 8081));
    }

    @Test
    void knownServiceIsResolvedThroughTheLoadBalancerAndLayeredSecureForHttps() throws Exception {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose("catalog-resource")).thenReturn(instance(true));
        HttpHost target = new HttpHost("https", "catalog-resource", -1);

        HttpRoute route = planner.determineRoute(target, null);

        assertThat(route.getTargetHost()).isEqualTo(new HttpHost("https", "localhost", 8081));
        // The critical bit: TLS is layered on the resolved route (not sent as plaintext).
        assertThat(route.isSecure()).isTrue();
    }

    @Test
    void insecureInstanceResolvesToAPlainHttpRoute() throws Exception {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose("catalog-resource")).thenReturn(instance(false));
        // the instance's scheme wins, as in Spring Cloud LB's LoadBalancerUriTools.reconstructURI
        HttpHost target = new HttpHost("https", "catalog-resource", -1);

        HttpRoute route = planner.determineRoute(target, null);

        assertThat(route.getTargetHost()).isEqualTo(new HttpHost("http", "localhost", 8081));
        assertThat(route.isSecure()).isFalse();
    }

    @Test
    void httpEndpointOnASecureInstanceIsUpgradedToTls() throws Exception {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose("catalog-resource")).thenReturn(instance(true));

        HttpRoute route = planner.determineRoute(new HttpHost("http", "catalog-resource", -1), null);

        assertThat(route.getTargetHost()).isEqualTo(new HttpHost("https", "localhost", 8081));
        assertThat(route.isSecure()).isTrue();
    }

    @Test
    void noAliveInstanceThrowsTheDedicatedException() {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose("catalog-resource")).thenReturn(null);
        HttpHost target = new HttpHost("https", "catalog-resource", -1);

        assertThatThrownBy(() -> planner.determineRoute(target, null))
                .isInstanceOfSatisfying(NoAvailableInstanceException.class,
                        ex -> assertThat(ex.getServiceId()).isEqualTo("catalog-resource"))
                .hasMessageContaining("catalog-resource");
    }

    @Test
    void quotedCookieValuesAreUnquoted() {
        MultiValueMap<String, String> cookies = LoadBalancerRoutePlanner.cookiesOf(
                request("stickyId=\"STICKY-1\"; empty=\"\"; lone=\"; plain=v"));

        assertThat(cookies.getFirst("stickyId")).isEqualTo("STICKY-1");
        assertThat(cookies.getFirst("empty")).isEmpty();
        // a single DQUOTE is not a quoted value - left as is
        assertThat(cookies.getFirst("lone")).isEqualTo("\"");
        assertThat(cookies.getFirst("plain")).isEqualTo("v");
    }

    @Test
    void theThreeArgOverloadPassesTheRequestsMethodUriAndCookiesToChoose() throws Exception {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose(eq("catalog-resource"), any(Request.class))).thenReturn(instance(true));

        planner.determineRoute(new HttpHost("https", "catalog-resource", -1),
                request("JSESSIONID=abc123; stickyId=STICKY-1; theme=dark"), null);

        ArgumentCaptor<Request<?>> captor = ArgumentCaptor.captor();
        org.mockito.Mockito.verify(loadBalancer).choose(eq("catalog-resource"), captor.capture());
        RequestDataContext context = (RequestDataContext) captor.getValue().getContext();
        assertThat(context.getClientRequest().getHttpMethod()).isEqualTo(HttpMethod.GET);
        assertThat(context.getClientRequest().getUrl())
                .hasToString("https://catalog-resource/api/catalog/items");
        // Every cookie of the header is parsed, not just the first — Spring's own RequestData(HttpRequest)
        // splits the raw header on '=' alone and would stop at JSESSIONID.
        assertThat(context.getClientRequest().getCookies().getFirst("stickyId")).isEqualTo("STICKY-1");
        assertThat(context.getClientRequest().getCookies().getFirst("theme")).isEqualTo("dark");
    }

    @Test
    void aRequestWithoutCookiesStillResolves() throws Exception {
        when(discoveryClient.getServices()).thenReturn(List.of("catalog-resource"));
        when(loadBalancer.choose(eq("catalog-resource"), any(Request.class))).thenReturn(instance(true));

        HttpRoute route = planner.determineRoute(new HttpHost("https", "catalog-resource", -1),
                request(null), null);

        assertThat(route.getTargetHost()).isEqualTo(new HttpHost("https", "localhost", 8081));
    }
}
