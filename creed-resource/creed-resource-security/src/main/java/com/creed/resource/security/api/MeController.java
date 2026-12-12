package com.creed.resource.security.api;

import com.creed.resource.security.api.dto.MeResponse;
import com.creed.resource.security.jwt.JwtVerifier;
import com.creed.resource.security.jwt.TokenType;
import com.creed.resource.security.web.AccessTokenAuthentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Any valid access token: what the server sees in it. */
@RestController
public class MeController {

    private final JwtVerifier verifier;

    public MeController(JwtVerifier verifier) {
        this.verifier = verifier;
    }

    @GetMapping("/me")
    public MeResponse me(AccessTokenAuthentication authentication) {
        Jwt jwt = authentication.getToken();
        return new MeResponse(
                authentication.getName(),
                authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).sorted().toList(),
                jwt.getId(),
                jwt.getIssuedAt(),
                jwt.getExpiresAt(),
                verifier.isAboutToExpire(TokenType.ACCESS, jwt),
                verifier.isExpiredWithinLeeway(jwt));
    }
}
