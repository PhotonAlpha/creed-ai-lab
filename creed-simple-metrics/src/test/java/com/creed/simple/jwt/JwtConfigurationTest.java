package com.creed.simple.jwt;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A generated RSA key stands in for the creed-partner-server bundle: no PKI in tests. */
class JwtConfigurationTest {

    private static final String ISSUER = "https://localhost:8096/simple";
    private static final JwtProperties PROPS = new JwtProperties(ISSUER, Duration.ofSeconds(60), Map.of(
            TokenType.ACCESS, new JwtProperties.TypeSettings(List.of("creed-partner"), Duration.ofMinutes(5),
                    Set.of("sub", "scope"), Duration.ofSeconds(60)),
            TokenType.SERVICE, new JwtProperties.TypeSettings(List.of("creed-services"), Duration.ofSeconds(60),
                    Set.of("sub"), null)));
    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");

    private static JWKSource<SecurityContext> jwkSource;
    private static JwtEncoder encoder;

    @BeforeAll
    static void key() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("creed-gateway-partner").generate();
        jwkSource = new ImmutableJWKSet<>(new JWKSet(key));
        encoder = new NimbusJwtEncoder(jwkSource);
    }

    private static Clock at(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static AccessTokenIssuer accessIssuer() {
        return new AccessTokenIssuer(encoder, PROPS, at(NOW));
    }

    private static ServiceTokenIssuer serviceIssuer() {
        return new ServiceTokenIssuer(encoder, PROPS, at(NOW));
    }

    private static JwtDecoder decoderAt(Instant instant) {
        return JwtConfiguration.jwtDecoder(JwtConfiguration.rsaPublicKey(jwkSource), PROPS, at(instant));
    }

    private static JwtVerifier verifierAt(Instant instant) {
        return new JwtVerifier(decoderAt(instant), PROPS, at(instant));
    }

    private static String access() {
        return accessIssuer().issue("alice", List.of("order.read")).getTokenValue();
    }

    private static String service() {
        return serviceIssuer().issue("creed-simple-metrics").getTokenValue();
    }

    // ---- issuing ----

    @Test
    void accessTokenCarriesTheStandardClaimsItsTypAndScope() {
        Jwt jwt = accessIssuer().issue("alice", List.of("order.read", "order.write", "order.read"),
                Map.of("client_id", "portal"));

        assertThat(jwt.getHeaders()).containsEntry("alg", SignatureAlgorithm.RS256).containsEntry("typ", "at+jwt")
                .containsEntry("kid", "creed-gateway-partner");
        assertThat(jwt.getClaimAsString(JwtClaimNames.ISS)).isEqualTo(ISSUER);
        assertThat(jwt.getAudience()).containsExactly("creed-partner");
        assertThat(jwt.getIssuedAt()).isEqualTo(NOW);
        assertThat(jwt.getNotBefore()).isEqualTo(NOW);
        assertThat(jwt.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        assertThat(jwt.getId()).isNotBlank();
        assertThat(jwt.getSubject()).isEqualTo("alice");
        assertThat(jwt.getClaimAsString("scope")).as("space-separated, de-duplicated").isEqualTo("order.read order.write");
        assertThat(jwt.getClaimAsString("client_id")).isEqualTo("portal");
    }

    @Test
    void extraClaimsCannotReplaceSubOrScope() {
        Jwt jwt = accessIssuer().issue("alice", List.of("order.read"), Map.of("sub", "mallory", "scope", "admin"));
        assertThat(jwt.getSubject()).isEqualTo("alice");
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("order.read");
    }

    @Test
    void accessTokenNeedsASubjectAndAScope() {
        assertThatThrownBy(() -> accessIssuer().issue("alice", List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> accessIssuer().issue("alice", List.of(" "))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> accessIssuer().issue("", List.of("a"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serviceTokenHasItsOwnAudienceTtlAndTyp() {
        Jwt jwt = serviceIssuer().issue("creed-simple-metrics");
        assertThat(jwt.getHeaders()).containsEntry("typ", "service+jwt");
        assertThat(jwt.getAudience()).containsExactly("creed-services");
        assertThat(jwt.getExpiresAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(jwt.getSubject()).isEqualTo("creed-simple-metrics");
    }

    @Test
    void everyTokenGetsItsOwnJti() {
        assertThat(serviceIssuer().issue("s").getId()).isNotEqualTo(serviceIssuer().issue("s").getId());
    }

    @Test
    void genericIssueMayShortenExpButNotExtendIt() {
        Jwt shorter = serviceIssuer().issue(c -> c.subject("s").expiresAt(NOW.plusSeconds(10)));
        assertThat(shorter.getExpiresAt()).isEqualTo(NOW.plusSeconds(10));
        assertThatThrownBy(() -> serviceIssuer().issue(c -> c.subject("s").expiresAt(NOW.plusSeconds(61))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exp");
    }

    @Test
    void genericIssueRefusesAnotherIssuerOrAMissingRequiredClaim() {
        assertThatThrownBy(() -> serviceIssuer().issue(c -> c.subject("s").issuer("https://evil.example")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("iss");
        assertThatThrownBy(() -> accessIssuer().issue(c -> c.subject("alice")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("scope");
    }

    @Test
    void issuersKnowTheirType() {
        List<JwtIssuer> all = List.of(accessIssuer(), serviceIssuer());
        assertThat(all).extracting(JwtIssuer::type).containsExactly(TokenType.ACCESS, TokenType.SERVICE);
    }

    // ---- the JwtDecoder bean: common checks only ----

    @Test
    void decoderAcceptsEveryTypeOfOurs() {
        assertThat(decoderAt(NOW).decode(access()).getSubject()).isEqualTo("alice");
        assertThat(decoderAt(NOW).decode(service()).getSubject()).isEqualTo("creed-simple-metrics");
    }

    @Test
    void expiredBeyondTheLeewayIsRefusedWithinItPasses() {
        String token = service(); // exp = NOW + 60s, leeway 60s
        assertThat(decoderAt(NOW.plusSeconds(119)).decode(token)).isNotNull();
        assertThatThrownBy(() -> decoderAt(NOW.plusSeconds(121)).decode(token))
                .isInstanceOf(JwtValidationException.class).hasMessageContaining("expired");
    }

    @Test
    void notYetValidIsRefused() {
        String token = serviceIssuer().issue(c -> c.subject("s").notBefore(NOW.plusSeconds(50))).getTokenValue();
        assertThatThrownBy(() -> decoderAt(NOW.minusSeconds(20)).decode(token))
                .isInstanceOf(JwtValidationException.class).hasMessageContaining("used before");
    }

    /** Signed with the right key and algorithm, but straight through the JwtEncoder: no issuer defaults or checks. */
    private static String raw(String typ, JwtClaimsSet.Builder claims) {
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).type(typ).build(),
                claims.build())).getTokenValue();
    }

    private static JwtClaimsSet.Builder validService() {
        return JwtClaimsSet.builder().issuer(ISSUER).audience(List.of("creed-services")).subject("s")
                .issuedAt(NOW).notBefore(NOW).expiresAt(NOW.plusSeconds(60));
    }

    @Test
    void theRawHelperProducesAValidToken() {
        assertThat(verifierAt(NOW).verify(TokenType.SERVICE, raw("service+jwt", validService()))).isNotNull();
    }

    @Test
    void decoderRefusesMissingExpOrNbfWrongIssuerOrForeignTyp() {
        JwtDecoder d = decoderAt(NOW);
        assertThatThrownBy(() -> d.decode(raw("service+jwt", validService().claims(c -> c.remove(JwtClaimNames.EXP)))))
                .isInstanceOf(JwtValidationException.class);
        assertThatThrownBy(() -> d.decode(raw("service+jwt", validService().claims(c -> c.remove(JwtClaimNames.NBF)))))
                .isInstanceOf(JwtValidationException.class);
        assertThatThrownBy(() -> d.decode(raw("service+jwt", validService().issuer("https://evil"))))
                .isInstanceOf(JwtValidationException.class).hasMessageContaining("iss");
        assertThatThrownBy(() -> d.decode(raw("JWT", validService()))).isInstanceOf(JwtValidationException.class);
    }

    @Test
    void anotherAlgorithmWithTheSameKeyIsRefused() {
        String rs512 = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS512).type("service+jwt").build(), validService().build()))
                .getTokenValue();
        assertThatThrownBy(() -> decoderAt(NOW).decode(rs512)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void aTokenSignedByAnotherKeyIsRefused() throws Exception {
        RSAKey other = new RSAKeyGenerator(2048).keyID("creed-gateway-partner").generate();
        String forged = new ServiceTokenIssuer(new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(other))), PROPS,
                at(NOW)).issue("s").getTokenValue();
        assertThatThrownBy(() -> decoderAt(NOW).decode(forged)).isInstanceOf(BadJwtException.class);
    }

    // ---- JwtVerifier: the type on top ----

    @Test
    void eachTypeVerifiesAsItself() {
        assertThat(verifierAt(NOW).verify(TokenType.ACCESS, access()).getSubject()).isEqualTo("alice");
        assertThat(verifierAt(NOW).verify(TokenType.SERVICE, service()).getSubject()).isEqualTo("creed-simple-metrics");
    }

    @Test
    void aTokenOfTheOtherTypeIsRefused() {
        assertThatThrownBy(() -> verifierAt(NOW).verify(TokenType.ACCESS, service()))
                .isInstanceOf(BadJwtException.class).hasMessageContaining("not a valid ACCESS token")
                .hasMessageContaining("typ is service+jwt").hasMessageContaining("claim 'scope' is missing");
        assertThatThrownBy(() -> verifierAt(NOW).verify(TokenType.SERVICE, access()))
                .isInstanceOf(BadJwtException.class).hasMessageContaining("not a valid SERVICE token");
    }

    @Test
    void verifierRefusesWrongAudienceOrMissingRequiredClaim() {
        JwtVerifier v = verifierAt(NOW);
        assertThatThrownBy(() -> v.verify(TokenType.SERVICE, raw("service+jwt", validService().audience(List.of("x")))))
                .isInstanceOf(BadJwtException.class).hasMessageContaining("aud [x]");
        assertThatThrownBy(() -> v.verify(TokenType.SERVICE,
                raw("service+jwt", validService().claims(c -> c.remove(JwtClaimNames.SUB)))))
                .isInstanceOf(BadJwtException.class).hasMessageContaining("claim 'sub' is missing");
    }

    @Test
    void verifierStillRunsTheDecoderChecks() {
        String token = service();
        assertThatThrownBy(() -> verifierAt(NOW.plusSeconds(121)).verify(TokenType.SERVICE, token))
                .isInstanceOf(JwtValidationException.class).hasMessageContaining("expired");
    }

    // ---- JwtRefresher: exp - 60s .. exp + 60s refreshes, past exp + 60s throws ----

    private static JwtRefresher refresherAt(Instant instant) {
        return new JwtRefresher(verifierAt(instant), List.of(
                new AccessTokenIssuer(encoder, PROPS, at(instant)), new ServiceTokenIssuer(encoder, PROPS, at(instant))));
    }

    /** Access token issued at NOW: exp = NOW + 5m. */
    private static final Instant EXP = NOW.plus(Duration.ofMinutes(5));

    private static String accessWithExtras() {
        return accessIssuer().issue("alice", List.of("order.read"), Map.of("client_id", "portal")).getTokenValue();
    }

    @Test
    void moreThanAMinuteBeforeExpNothingIsRefreshed() {
        JwtRefresher.Result r = refresherAt(EXP.minusSeconds(61)).verify(TokenType.ACCESS, accessWithExtras());
        assertThat(r.jwt().getSubject()).isEqualTo("alice");
        assertThat(r.refreshedToken()).isEmpty();
    }

    @Test
    void withinAMinuteBeforeExpItIsRefreshed() {
        Instant now = EXP.minusSeconds(59);
        JwtRefresher.Result r = refresherAt(now).verify(TokenType.ACCESS, accessWithExtras());
        Jwt fresh = r.refreshedToken().orElseThrow();
        assertThat(fresh.getIssuedAt()).isEqualTo(now);
        assertThat(fresh.getNotBefore()).isEqualTo(now);
        assertThat(fresh.getExpiresAt()).isEqualTo(now.plus(Duration.ofMinutes(5)));
        assertThat(fresh.getId()).isNotEqualTo(r.jwt().getId());
        assertThat(fresh.getHeaders()).containsEntry("typ", "at+jwt");
        assertThat(fresh.getSubject()).isEqualTo("alice");
        assertThat(fresh.getClaimAsString("scope")).isEqualTo("order.read");
        assertThat(fresh.getClaimAsString("client_id")).as("other claims carried over").isEqualTo("portal");
        assertThat(fresh.getAudience()).containsExactly("creed-partner");
        // the fresh one verifies as an access token, and is not due itself
        assertThat(refresherAt(now).verify(TokenType.ACCESS, fresh.getTokenValue()).refreshedToken()).isEmpty();
    }

    @Test
    void exactlyAtExpAndExpiredLessThanAMinuteAgoItIsValidAndRefreshed() {
        String token = accessWithExtras();
        assertThat(refresherAt(EXP).verify(TokenType.ACCESS, token).refreshedToken()).isPresent();
        assertThat(refresherAt(EXP.plusSeconds(59)).verify(TokenType.ACCESS, token).refreshedToken()).isPresent();
    }

    @Test
    void expiredMoreThanAMinuteAgoThrows() {
        String token = accessWithExtras();
        assertThatThrownBy(() -> refresherAt(EXP.plusSeconds(61)).verify(TokenType.ACCESS, token))
                .isInstanceOf(JwtValidationException.class).hasMessageContaining("expired");
    }

    @Test
    void serviceTokensAreNeverRefreshed() {
        String token = service(); // exp = NOW + 60s, no refresh window
        assertThat(refresherAt(NOW.plusSeconds(30)).verify(TokenType.SERVICE, token).refreshedToken()).isEmpty();
        assertThat(refresherAt(NOW.plusSeconds(90)).verify(TokenType.SERVICE, token).refreshedToken())
                .as("expired, within the leeway").isEmpty();
    }

    @Test
    void aboutToExpireIsTheLastMinuteBeforeExp() {
        Jwt jwt = accessIssuer().issue("alice", List.of("order.read")); // exp = EXP
        assertThat(verifierAt(EXP.minusSeconds(61)).isAboutToExpire(TokenType.ACCESS, jwt)).isFalse();
        assertThat(verifierAt(EXP.minusSeconds(60)).isAboutToExpire(TokenType.ACCESS, jwt)).isTrue();
        assertThat(verifierAt(EXP.minusSeconds(1)).isAboutToExpire(TokenType.ACCESS, jwt)).isTrue();
        assertThat(verifierAt(EXP).isAboutToExpire(TokenType.ACCESS, jwt)).as("expired, not about to").isFalse();
    }

    @Test
    void expiredWithinLeewayIsTheFirstMinuteFromExp() {
        Jwt jwt = accessIssuer().issue("alice", List.of("order.read"));
        assertThat(verifierAt(EXP.minusSeconds(1)).isExpiredWithinLeeway(jwt)).isFalse();
        assertThat(verifierAt(EXP).isExpiredWithinLeeway(jwt)).as("on exp = expired (RFC 7519)").isTrue();
        assertThat(verifierAt(EXP.plusSeconds(60)).isExpiredWithinLeeway(jwt)).isTrue();
        assertThat(verifierAt(EXP.plusSeconds(61)).isExpiredWithinLeeway(jwt)).isFalse();
    }

    @Test
    void serviceTokensAreNeverAboutToExpireButCanBeExpiredWithinLeeway() {
        Jwt jwt = serviceIssuer().issue("s"); // exp = NOW + 60s, no refresh window
        assertThat(verifierAt(NOW.plusSeconds(30)).isAboutToExpire(TokenType.SERVICE, jwt)).isFalse();
        assertThat(verifierAt(NOW.plusSeconds(90)).isExpiredWithinLeeway(jwt)).isTrue();
        assertThat(verifierAt(NOW.plusSeconds(90)).refreshDue(TokenType.SERVICE, jwt)).isFalse();
    }

    @Test
    void aRefreshWindowNotBelowTheTtlFailsAtBinding() {
        Map<TokenType, JwtProperties.TypeSettings> types = Map.of(
                TokenType.ACCESS, new JwtProperties.TypeSettings(List.of("a"), Duration.ofSeconds(60), Set.of(),
                        Duration.ofSeconds(60)),
                TokenType.SERVICE, PROPS.settings(TokenType.SERVICE));
        assertThatThrownBy(() -> new JwtProperties(ISSUER, Duration.ZERO, types))
                .hasMessageContaining("creed.jwt.types.access.refresh-window");
    }

    // ---- properties ----

    @Test
    void propertiesBindFromConfigKeys() {
        Map<String, String> source = Map.of(
                "creed.jwt.issuer", ISSUER,
                "creed.jwt.types.access.audience", "creed-partner",
                "creed.jwt.types.access.ttl", "5m",
                "creed.jwt.types.access.required-claims", "sub, scope",
                "creed.jwt.types.access.refresh-window", "60s",
                "creed.jwt.types.service.audience", "creed-services",
                "creed.jwt.types.service.ttl", "60s");
        JwtProperties p = new Binder(new MapConfigurationPropertySource(source))
                .bindOrCreate("creed.jwt", JwtProperties.class);
        assertThat(p.leeway()).as("default").isEqualTo(Duration.ofSeconds(60));
        assertThat(p.settings(TokenType.ACCESS).requiredClaims()).containsExactlyInAnyOrder("sub", "scope");
        assertThat(p.settings(TokenType.SERVICE).ttl()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.settings(TokenType.ACCESS).refreshWindow()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.settings(TokenType.SERVICE).refreshes()).as("absent = never").isFalse();
    }

    @Test
    void aTypeLeftUnconfiguredFailsAtBinding() {
        Map<TokenType, JwtProperties.TypeSettings> onlyAccess = Map.of(TokenType.ACCESS, PROPS.settings(TokenType.ACCESS));
        assertThatThrownBy(() -> new JwtProperties(ISSUER, Duration.ZERO, onlyAccess))
                .hasMessageContaining("creed.jwt.types.service");
    }
}
