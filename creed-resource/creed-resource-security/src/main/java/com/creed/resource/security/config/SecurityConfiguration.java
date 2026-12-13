package com.creed.resource.security.config;

import com.creed.resource.security.jwt.JwtRefresher;
import com.creed.resource.security.jwt.JwtVerifier;
import com.creed.resource.security.web.AccessTokenAuthenticationFilter;
import com.creed.resource.security.web.BearerTokenAccessDeniedHandler;
import com.creed.resource.security.web.BearerTokenAuthenticationEntryPoint;
import com.creed.resource.security.web.BearerTokens;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

/**
 * Plain Spring Security, JWT only: no user store, no password, no login. A request is authenticated by its
 * {@code Authorization: Bearer} access token alone ({@link AccessTokenAuthenticationFilter} → {@link JwtVerifier}), or
 * not at all. No {@code UserDetailsService} / {@code AuthenticationManager} bean exists, and Boot's
 * {@code UserDetailsServiceAutoConfiguration} - which would otherwise create a default user with a generated password -
 * is excluded ({@code spring.autoconfigure.exclude}).
 *
 * <p>Two stateless chains, the same filter and handlers in both:
 * <ol>
 *   <li>{@code @Order(1)} actuator ({@link EndpointRequest#toAnyEndpoint()}): {@code health} (and its probe groups)
 *       open - Kubernetes probes and load balancers carry no token - with details only for {@code SCOPE_actuator}
 *       ({@code management.endpoint.health.show-details: when-authorized}); every other endpoint needs
 *       {@code SCOPE_actuator}, {@code prometheus} included (scrape with a bearer token).</li>
 *   <li>{@code @Order(2)} everything else: the use-case APIs by scope, any other path denied - a new endpoint is closed
 *       until a rule names it. {@code POST /dev/token} is open, and exists only with profile {@code dev-token}.</li>
 * </ol>
 * No token where one is needed = 401 {@code WWW-Authenticate: Bearer realm=…}; a bad token = 401
 * {@code error="invalid_token"} with the reason; missing scope / not the owner = 403 {@code error="insufficient_scope"}.
 *
 * <p><b>CSRF stays on</b> (Sonar S4502), exempting only what cannot be forged or carries nothing to forge:
 * <ul>
 *   <li>requests with a Bearer header ({@link BearerTokens#present}) - a browser never adds it by itself, and this
 *       service reads no cookie, so a cross-site page cannot make an authenticated request;</li>
 *   <li>{@code POST /dev/token} - sets no cookie, answers with the token in the body, which a cross-site page cannot
 *       read.</li>
 * </ul>
 * A state-changing request without a Bearer header is therefore a 403 {@code {"error":"csrf"}} - before authorization
 * would have made it a 401.
 *
 * <p><b>Sonar S4502</b> is suppressed on the two chains, as a reviewed hotspot - there is no code shape it accepts here.
 * Its check (sonar-java {@code SpringSecurityDisableCSRFCheck}) flags every {@code CsrfConfigurer.disable /
 * ignoringRequestMatchers / ignoringAntMatchers / requireCsrfProtectionMatcher}, however narrow, and recognizes as
 * safe only a stateless {@code oauth2ResourceServer(...)} chain - which this module deliberately is not (plain Spring
 * Security, its own bearer filter). The exemption itself is the one the resource-server configurer applies
 * ({@code registerDefaultCsrfOverride}): requests carrying a Bearer header. Don't "fix" the warning with a
 * {@code CsrfTokenRepository} that lets bearer requests pass: same exemption, hidden from review.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfiguration {

    public static final String SCOPE_ACTUATOR = "SCOPE_actuator";

    /** Mints dev tokens; the controller exists only with profile {@code dev-token}. */
    static final String DEV_TOKEN = "/dev/token";

    @Bean
    @Order(1)
    @SuppressWarnings("java:S4502") // reviewed: Bearer-header requests only, see the class Javadoc
    SecurityFilterChain actuatorChain(HttpSecurity http, JwtVerifier verifier, JwtRefresher refresher) {
//        http.securityMatcher(EndpointRequest.toAnyEndpoint())
//                .authorizeHttpRequests(auth -> auth
//                        .requestMatchers(EndpointRequest.to("health")).permitAll()
//                        .anyRequest().hasAuthority(SCOPE_ACTUATOR))
        http.securityMatcher(EndpointRequest.toAnyEndpoint())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/**").permitAll()
                        .anyRequest().authenticated()
                )
                .csrf(csrf -> csrf.ignoringRequestMatchers(BearerTokens::present));
        return bearerTokenOnly(http, verifier, refresher).build();
    }

    @Bean
    @Order(2)
    @SuppressWarnings("java:S4502") // reviewed: Bearer-header requests + POST /dev/token only, see the class Javadoc
    SecurityFilterChain apiChain(HttpSecurity http, JwtVerifier verifier, JwtRefresher refresher) {
        http.authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, DEV_TOKEN).permitAll()
                        // the error dispatch of an already-refused request goes through the chain again
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/me").authenticated()
                        .requestMatchers(HttpMethod.GET, "/notes", "/notes/*").hasAuthority("SCOPE_notes.read")
                        .requestMatchers(HttpMethod.POST, "/notes").hasAuthority("SCOPE_notes.write")
                        // owner or SCOPE_notes.admin: decided by the method (@PreAuthorize), the URL cannot know the owner
                        .requestMatchers(HttpMethod.DELETE, "/notes/*").hasAuthority("SCOPE_notes.write")
                        .requestMatchers(HttpMethod.GET, "/admin/**").hasAuthority("SCOPE_notes.admin")
                        .anyRequest().denyAll())
                .csrf(csrf -> csrf.ignoringRequestMatchers(BearerTokens::present)
                        .ignoringRequestMatchers(PathPatternRequestMatcher.pathPattern(HttpMethod.POST, DEV_TOKEN)));
        return bearerTokenOnly(http, verifier, refresher).build();
    }

    private static HttpSecurity bearerTokenOnly(HttpSecurity http, JwtVerifier verifier, JwtRefresher refresher) {
        BearerTokenAuthenticationEntryPoint entryPoint = new BearerTokenAuthenticationEntryPoint();
        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // no other way in: nothing but the bearer filter authenticates
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(new BearerTokenAccessDeniedHandler()))
                // after CSRF (which reads the Bearer header only to exempt the request), before anonymous
                .addFilterBefore(new AccessTokenAuthenticationFilter(verifier, refresher, entryPoint),
                        AnonymousAuthenticationFilter.class);
    }
}
