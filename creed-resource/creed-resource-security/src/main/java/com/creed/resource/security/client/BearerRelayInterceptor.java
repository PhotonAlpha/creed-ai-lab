package com.creed.resource.security.client;

import com.creed.resource.security.web.AccessTokenAuthentication;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;

import java.io.IOException;

/**
 * Token relay: sets {@code Authorization: Bearer} on an outgoing request to the access token of the request being
 * served - {@link AccessTokenAuthentication#currentToken()}, i.e. the one refreshed in this request if it was due. It
 * REPLACES an Authorization header the caller set, so a downstream call never goes out with a token about to expire.
 * <p>
 * Read from the {@code SecurityContext}, not from the {@code HttpServletRequest}: the Authentication is the one place
 * the effective token lives (the request still carries the old one). The context is per thread: off the request thread
 * ({@code @Async}, an executor) it must be propagated ({@code DelegatingSecurityContextAsyncTaskExecutor}), or the
 * request goes out without a token. No access token in the context (anonymous, another Authentication) → the request is
 * left as it is.
 * <p>
 * Only on clients whose targets accept this token (its {@code aud} is this service's): never a global
 * {@code RestClientCustomizer} - every RestClient would hand the user's token to whatever host it calls.
 */
public class BearerRelayInterceptor implements ClientHttpRequestInterceptor {

    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        Authentication authentication = contexts.getContext().getAuthentication();
        if (authentication instanceof AccessTokenAuthentication access) {
            request.getHeaders().setBearerAuth(access.currentToken().getTokenValue());
        }
        return execution.execute(request, body);
    }
}
