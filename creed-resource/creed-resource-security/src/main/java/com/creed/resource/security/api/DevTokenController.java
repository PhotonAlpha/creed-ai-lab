package com.creed.resource.security.api;

import com.creed.resource.security.api.dto.DevTokenRequest;
import com.creed.resource.security.api.dto.TokenResponse;
import com.creed.resource.security.jwt.AccessTokenIssuer;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Arrays;

/**
 * Profile {@code dev-token} only: mints an access token for any {@code sub} / {@code scope}, no credentials asked.
 * This service authenticates nobody - it only verifies tokens; in a real deployment they come from whoever owns the
 * signing key. The endpoint exists so the {@code .http} file has tokens to send. Without the profile the bean does not
 * exist and the path is a 404. Never enable it where the key is a real one.
 */
@Slf4j
@Profile("dev-token")
@RestController
public class DevTokenController {

    private final AccessTokenIssuer issuer;

    public DevTokenController(AccessTokenIssuer issuer) {
        this.issuer = issuer;
        log.warn("POST /dev/token is ON (profile dev-token): anyone can mint an access token with any scope");
    }

    @PostMapping("/dev/token")
    public ResponseEntity<TokenResponse> token(@Valid @RequestBody DevTokenRequest request) {
        Jwt jwt = issuer.issue(request.subject(), Arrays.asList(request.scope().trim().split("\\s+")));
        long expiresIn = Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt()).toSeconds();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new TokenResponse(jwt.getTokenValue(), "Bearer", expiresIn, jwt.getClaimAsString("scope")));
    }
}
