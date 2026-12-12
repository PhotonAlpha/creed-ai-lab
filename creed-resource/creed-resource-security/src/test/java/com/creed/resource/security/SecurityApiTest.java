package com.creed.resource.security;

import com.creed.resource.security.jwt.AccessTokenIssuer;
import com.creed.resource.security.web.AccessTokenAuthenticationFilter;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole chain on the real context: bearer token → URL rules / method security / actuator → refresh. Tokens are
 * minted with {@link AccessTokenIssuer} - this service has no login. Paths without the context path
 * ({@code /api/security}): MockMvc does not apply it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
// explicit: a static nested @TestConfiguration is found for this class, not for its @Nested classes
@Import(SecurityApiTest.Clocks.class)
class SecurityApiTest {

    static final String READER = "notes.read";
    static final String WRITER = "notes.read notes.write";
    static final String ADMIN = "notes.read notes.write notes.admin actuator";

    @TestConfiguration
    static class Clocks {

        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    MutableClock clock;

    @Autowired
    JwtEncoder encoder;

    @Autowired
    AccessTokenIssuer issuer;

    @BeforeEach
    void resetClock() {
        clock.reset();
    }

    String token(String subject, String scope) {
        return issuer.issue(subject, List.of(scope.split(" "))).getTokenValue();
    }

    static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String token) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    @Nested
    class JwtOnly {

        @Test
        void noUserStoreNoPasswordLogin(@Autowired ApplicationContext context) {
            assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
            assertThat(context.getBeanNamesForType(AuthenticationManager.class)).isEmpty();
        }

        @Test
        void basicAuthIsNotAWayIn() throws Exception {
            mvc.perform(get("/me").header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNzd29yZA=="))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("Bearer")));
        }

        @Test
        void devTokenEndpointIsAbsentWithoutItsProfile() throws Exception {
            mvc.perform(post("/dev/token").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"subject\":\"x\",\"scope\":\"actuator\"}"))
                    .andExpect(status().isNotFound());
        }
    }

    @Nested
    class BearerToken {

        @Test
        void noTokenIs401WithBearerChallenge() throws Exception {
            mvc.perform(get("/me"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("Bearer realm=")))
                    .andExpect(jsonPath("$.error").value("unauthorized"));
        }

        @Test
        void malformedTokenIsInvalidToken() throws Exception {
            mvc.perform(bearer(get("/me"), "not-a-jwt"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("error=\"invalid_token\"")))
                    .andExpect(jsonPath("$.error").value("invalid_token"));
        }

        @Test
        void emptyBearerHeaderIsInvalidToken() throws Exception {
            mvc.perform(get("/me").header(HttpHeaders.AUTHORIZATION, "Bearer "))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("invalid_token")));
        }

        @Test
        void badTokenOnAnOpenEndpointIsStill401() throws Exception {
            // a token that fails is never downgraded to "anonymous"
            mvc.perform(bearer(get("/actuator/health"), "not-a-jwt")).andExpect(status().isUnauthorized());
        }

        @Test
        void meShowsSubjectAndScopes() throws Exception {
            mvc.perform(bearer(get("/me"), token("reader", READER)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.subject").value("reader"))
                    .andExpect(jsonPath("$.authorities", hasItem("SCOPE_notes.read")))
                    .andExpect(jsonPath("$.aboutToExpire").value(false));
        }

        @Test
        void tokenCarriesTypAudienceAndKid() throws Exception {
            SignedJWT jwt = SignedJWT.parse(token("writer", WRITER));
            assertThat(jwt.getHeader().getType().getType()).isEqualTo("at+jwt");
            assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
            assertThat(jwt.getHeader().getKeyID()).isEqualTo("creed-security-jwt-test");
            assertThat(jwt.getJWTClaimsSet().getAudience()).containsExactly("creed-resource-security");
            assertThat(jwt.getJWTClaimsSet().getStringClaim("scope")).isEqualTo(WRITER);
        }

        @Test
        void tokenSignedWithAnotherKeyIsRefused() throws Exception {
            String forged = otherKeyEncoder().encode(JwtEncoderParameters.from(
                    JwsHeader.with(SignatureAlgorithm.RS256).type("at+jwt").build(), claims("admin"))).getTokenValue();
            mvc.perform(bearer(get("/me"), forged)).andExpect(status().isUnauthorized());
        }

        @Test
        void tokenWithoutTheAccessTypIsRefused() throws Exception {
            // our key, every claim right - but typ JWT, not at+jwt (explicit typing, RFC 8725 §3.11)
            String plainJwt = encoder.encode(JwtEncoderParameters.from(
                    JwsHeader.with(SignatureAlgorithm.RS256).type("JWT").build(), claims("admin"))).getTokenValue();
            mvc.perform(bearer(get("/me"), plainJwt))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("invalid_token")));
        }

        @Test
        void tokenForAnotherAudienceIsRefused() throws Exception {
            Jwt other = issuer.issue(c -> c.subject("admin").claim("scope", READER).audience(List.of("someone-else")));
            mvc.perform(bearer(get("/me"), other.getTokenValue()))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("aud")));
        }

        JwtClaimsSet claims(String subject) {
            Instant now = clock.instant();
            return JwtClaimsSet.builder()
                    .issuer("http://localhost/api/security")
                    .audience(List.of("creed-resource-security"))
                    .subject(subject)
                    .claim("scope", ADMIN)
                    .issuedAt(now).notBefore(now).expiresAt(now.plusSeconds(300))
                    .id(UUID.randomUUID().toString())
                    .build();
        }

        JwtEncoder otherKeyEncoder() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            var pair = generator.generateKeyPair();
            RSAKey key = new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey((RSAPrivateKey) pair.getPrivate())
                    .keyID("creed-security-jwt-test") // same kid: only the signature tells them apart
                    .build();
            JWKSource<SecurityContext> source = new ImmutableJWKSet<>(new JWKSet(key));
            return new NimbusJwtEncoder(source);
        }
    }

    @Nested
    class Notes {

        @Test
        void readerReadsButCannotWrite() throws Exception {
            String reader = token("reader", READER);
            mvc.perform(bearer(get("/notes"), reader)).andExpect(status().isOk());
            mvc.perform(bearer(post("/notes"), reader).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("insufficient_scope")));
        }

        @Test
        void onlyTheOwnerOrAnAdminDeletes() throws Exception {
            String writer = token("writer", WRITER);
            String writer2 = token("writer2", WRITER);
            String admin = token("admin", ADMIN);

            int first = create(writer, "mine");
            mvc.perform(bearer(get("/notes/" + first), writer2))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.owner").value("writer"));
            mvc.perform(bearer(delete("/notes/" + first), writer2))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("insufficient_scope")));
            mvc.perform(bearer(delete("/notes/" + first), writer)).andExpect(status().isNoContent());
            mvc.perform(bearer(delete("/notes/" + first), writer)).andExpect(status().isNotFound());

            int second = create(writer, "admin removes it");
            mvc.perform(bearer(delete("/notes/" + second), admin)).andExpect(status().isNoContent());
        }

        @Test
        void csrfStaysOnButBearerRequestsAreExempt() throws Exception {
            // no bearer token: the CSRF filter refuses the POST before authorization is looked at
            mvc.perform(post("/notes").contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE))
                    .andExpect(jsonPath("$.error").value("csrf"));
            // with one: exempt, no CSRF token needed
            mvc.perform(bearer(post("/notes"), token("writer", WRITER)).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"x\"}"))
                    .andExpect(status().isCreated());
            // reads are never CSRF-checked: still 401
            mvc.perform(get("/notes")).andExpect(status().isUnauthorized());
        }

        @Test
        void unknownNoteIs404NotForbidden() throws Exception {
            mvc.perform(bearer(delete("/notes/999999"), token("writer2", WRITER))).andExpect(status().isNotFound());
        }

        @Test
        void missingTitleIsABadRequest() throws Exception {
            mvc.perform(bearer(post("/notes"), token("writer", WRITER)).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"content\":\"no title\"}"))
                    .andExpect(status().isBadRequest());
        }

        int create(String token, String title) throws Exception {
            MvcResult result = mvc.perform(bearer(post("/notes"), token).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"" + title + "\"}"))
                    .andExpect(status().isCreated())
                    .andExpect(header().string(HttpHeaders.LOCATION, containsString("/notes/")))
                    .andReturn();
            return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
        }
    }

    @Nested
    class Admin {

        @Test
        void statsNeedTheAdminScope() throws Exception {
            mvc.perform(bearer(get("/admin/notes/stats"), token("writer", WRITER))).andExpect(status().isForbidden());
            mvc.perform(bearer(get("/admin/notes/stats"), token("admin", ADMIN))).andExpect(status().isOk());
        }

        @Test
        void theScopeInTheTokenCountsNotTheSubject() throws Exception {
            mvc.perform(bearer(get("/admin/notes/stats"), token("admin", READER))).andExpect(status().isForbidden());
        }

        @Test
        void aPathNoRuleNamesIsDenied() throws Exception {
            mvc.perform(bearer(get("/not-mapped"), token("admin", ADMIN))).andExpect(status().isForbidden());
        }
    }

    @Nested
    class Actuator {

        @Test
        void healthIsOpenButDetailsNeedTheActuatorScope() throws Exception {
            mvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.components").doesNotExist());
            mvc.perform(bearer(get("/actuator/health"), token("reader", READER)))
                    .andExpect(jsonPath("$.components").doesNotExist());
            mvc.perform(bearer(get("/actuator/health"), token("admin", ADMIN)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.components").exists());
        }

        @Test
        void probesAreOpen() throws Exception {
            mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
            mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        }

        @Test
        void otherEndpointsNeedTheActuatorScope() throws Exception {
            String reader = token("reader", READER);
            String ops = token("ops", "actuator");
            for (String endpoint : List.of("/actuator", "/actuator/metrics", "/actuator/env", "/actuator/prometheus")) {
                mvc.perform(get(endpoint)).andExpect(status().isUnauthorized());
                mvc.perform(bearer(get(endpoint), reader)).andExpect(status().isForbidden());
                mvc.perform(bearer(get(endpoint), ops)).andExpect(status().isOk());
            }
        }
    }

    @Nested
    class Refresh {

        @Test
        void freshTokenIsNotRefreshed() throws Exception {
            mvc.perform(bearer(get("/me"), token("reader", READER)))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist(AccessTokenAuthenticationFilter.HEADER));
        }

        @Test
        void aboutToExpireGetsAFreshTokenWithTheSameIdentity() throws Exception {
            String old = token("writer", WRITER);
            clock.advance(Duration.ofMinutes(4).plusSeconds(30)); // 30s before exp, inside the 60s window

            MvcResult result = mvc.perform(bearer(get("/me"), old))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.aboutToExpire").value(true))
                    .andExpect(header().string(AccessTokenAuthenticationFilter.EXPIRES_HEADER, "300"))
                    .andReturn();
            String fresh = result.getResponse().getHeader(AccessTokenAuthenticationFilter.HEADER);
            assertThat(fresh).isNotBlank().isNotEqualTo(old);

            var oldClaims = SignedJWT.parse(old).getJWTClaimsSet();
            var freshClaims = SignedJWT.parse(fresh).getJWTClaimsSet();
            assertThat(freshClaims.getSubject()).isEqualTo("writer");
            assertThat(freshClaims.getStringClaim("scope")).isEqualTo(oldClaims.getStringClaim("scope"));
            assertThat(freshClaims.getJWTID()).isNotEqualTo(oldClaims.getJWTID());
            assertThat(freshClaims.getExpirationTime()).isAfter(oldClaims.getExpirationTime());

            // the fresh token works, and is not due itself
            mvc.perform(bearer(get("/notes"), fresh))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist(AccessTokenAuthenticationFilter.HEADER));
        }

        @Test
        void expiredWithinLeewayStillWorksAndIsRefreshed() throws Exception {
            String old = token("reader", READER);
            clock.advance(Duration.ofMinutes(5).plusSeconds(30)); // 30s past exp, leeway 60s

            mvc.perform(bearer(get("/me"), old))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.expiredWithinLeeway").value(true))
                    .andExpect(header().exists(AccessTokenAuthenticationFilter.HEADER));
        }

        @Test
        void expiredBeyondLeewayIs401() throws Exception {
            String old = token("reader", READER);
            clock.advance(Duration.ofMinutes(6).plusSeconds(1));

            mvc.perform(bearer(get("/me"), old))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("expired")))
                    .andExpect(header().doesNotExist(AccessTokenAuthenticationFilter.HEADER));
        }

        @Test
        void refusedRequestStillHandsOutTheFreshToken() throws Exception {
            String reader = token("reader", READER);
            clock.advance(Duration.ofMinutes(4).plusSeconds(30));

            mvc.perform(bearer(post("/notes"), reader).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().exists(AccessTokenAuthenticationFilter.HEADER));
        }
    }

    @Test
    void theTestClockIsTheOneInUse(@Autowired Clock injected) {
        assertThat(injected).isSameAs(clock);
    }
}
