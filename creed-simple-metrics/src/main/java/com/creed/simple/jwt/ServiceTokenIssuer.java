package com.creed.simple.jwt;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.util.Assert;

import java.time.Clock;

/** {@link TokenType#SERVICE}: {@code typ: service+jwt}, {@code sub} = the calling service, short-lived. */
public class ServiceTokenIssuer extends AbstractJwtIssuer {

    public ServiceTokenIssuer(JwtEncoder encoder, JwtProperties properties, Clock clock) {
        super(TokenType.SERVICE, encoder, properties, clock);
    }

    public Jwt issue(String callingService) {
        Assert.hasText(callingService, "callingService is required");
        return issue(c -> c.subject(callingService));
    }
}
