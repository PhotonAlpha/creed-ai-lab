package com.creed.resource.security.client;

import com.creed.resource.security.jwt.JwtRefresher;
import com.creed.resource.security.jwt.JwtVerifier;
import com.creed.resource.security.jwt.TokenType;
import com.creed.resource.security.web.AccessTokenAuthentication;
import com.creed.resource.security.web.AccessTokenAuthenticationFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The relay on its own, then end to end: a token due for refresh → the filter refreshes it → a downstream call made by
 * the same request goes out with the FRESH token. No Spring context, no key: tokens are plain {@code Jwt} values.
 */
class BearerRelayInterceptorTest {

    static final String DOWNSTREAM = "https://downstream.test/api/items";

    MockRestServiceServer downstream;
    RestClient client;

    @BeforeEach
    void client() {
        RestClient.Builder builder = RestClient.builder().requestInterceptor(new BearerRelayInterceptor());
        downstream = MockRestServiceServer.bindTo(builder).build();
        client = builder.build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void notRefreshedRelaysTheIncomingToken() {
        authenticate(new AccessTokenAuthentication(token("incoming")));
        downstream.expect(requestTo(DOWNSTREAM))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer incoming"))
                .andRespond(withSuccess());

        callDownstream(null);
        downstream.verify();
    }

    @Test
    void refreshedRelaysTheFreshTokenAndReplacesTheCallersHeader() {
        authenticate(new AccessTokenAuthentication(token("incoming"), token("fresh")));
        downstream.expect(requestTo(DOWNSTREAM))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fresh")) // one value: replaced, not added
                .andRespond(withSuccess());

        callDownstream("Bearer set-by-the-caller");
        downstream.verify();
    }

    @Test
    void noAccessTokenInTheContextLeavesTheRequestAlone() {
        downstream.expect(requestTo(DOWNSTREAM))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess());
        callDownstream(null);
        downstream.verify();

        downstream.reset();
        authenticate(new TestingAuthenticationToken("someone", "secret", "ROLE_USER"));
        downstream.expect(requestTo(DOWNSTREAM))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Basic caller")) // not ours to touch
                .andRespond(withSuccess());
        callDownstream("Basic caller");
        downstream.verify();
    }

    @Test
    void aRequestWhoseTokenIsDueCallsDownstreamWithTheFreshOne() throws Exception {
        Jwt incoming = token("incoming");
        Jwt fresh = token("fresh");
        JwtVerifier verifier = mock(JwtVerifier.class);
        JwtRefresher refresher = mock(JwtRefresher.class);
        when(verifier.verify(TokenType.ACCESS, "incoming")).thenReturn(incoming);
        when(refresher.refreshIfDue(eq(TokenType.ACCESS), any())).thenReturn(Optional.of(fresh));
        AccessTokenAuthenticationFilter filter = new AccessTokenAuthenticationFilter(verifier, refresher,
                (request, response, ex) -> response.sendError(401));

        downstream.expect(requestTo(DOWNSTREAM))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fresh"))
                .andRespond(withSuccess());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/notes");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer incoming");
        MockHttpServletResponse response = new MockHttpServletResponse();
        // the "controller": what this request does while it runs
        FilterChain chain = (req, res) -> callDownstream(null);

        filter.doFilter(request, response, chain);

        downstream.verify();
        assertThat(response.getHeader(AccessTokenAuthenticationFilter.HEADER)).isEqualTo("fresh");
        // the incoming token still authenticated the request: the same identity, its own jti for the audit
        AccessTokenAuthentication authentication =
                (AccessTokenAuthentication) SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication.getToken()).isSameAs(incoming);
        assertThat(authentication.currentToken()).isSameAs(fresh);
    }

    void callDownstream(String authorization) {
        RestClient.RequestHeadersSpec<?> spec = client.get().uri(DOWNSTREAM);
        if (authorization != null) {
            spec.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        spec.retrieve().toBodilessEntity();
    }

    static void authenticate(org.springframework.security.core.Authentication authentication) {
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    static Jwt token(String value) {
        Instant now = Instant.now();
        return Jwt.withTokenValue(value)
                .header("alg", "RS256")
                .subject("alice")
                .claim("scope", "notes.read")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(300))
                .jti(value + "-jti")
                .build();
    }
}
