package com.creed.simple.jwt;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.JwtValidationException;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Verifies a token <em>as a given {@link TokenType}</em>, in two layers:
 * <ol>
 *   <li>the {@link JwtDecoder} bean - what holds for every type: RS256 signature with this key, {@code exp} / {@code nbf}
 *       required ± leeway, {@code iss}, {@code typ} one of ours ({@link JwtConfiguration#jwtDecoder});</li>
 *   <li>the type's own validator, on the decoded {@link Jwt}: {@code typ} = this type's, {@code aud} names one of its
 *       audiences, its required claims present.</li>
 * </ol>
 * The decoder alone says "signed by us, current, ours" - not which kind of token, nor for whom. Code that authorizes
 * a request calls this with the type it expects.
 */
public class JwtVerifier {

    private final JwtDecoder decoder;
    private final Map<TokenType, OAuth2TokenValidator<Jwt>> validators = new EnumMap<>(TokenType.class);

    public JwtVerifier(JwtDecoder decoder, JwtProperties properties) {
        this.decoder = decoder;
        for (TokenType type : TokenType.values()) {
            validators.put(type, typeValidator(type, properties.settings(type)));
        }
    }

    /**
     * @throws BadJwtException bad signature / algorithm, or a failed check - then a {@link JwtValidationException}
     *                         whose {@code getErrors()} names each one
     */
    public Jwt verify(TokenType expected, String token) {
        Jwt jwt = decoder.decode(token);
        OAuth2TokenValidatorResult result = validators.get(expected).validate(jwt);
        if (result.hasErrors()) {
            String description = result.getErrors().iterator().next().getDescription();
            throw new JwtValidationException("not a valid " + expected + " token: " + description, result.getErrors());
        }
        return jwt;
    }

    static OAuth2TokenValidator<Jwt> typeValidator(TokenType type, JwtProperties.TypeSettings settings) {
        JwtTypeValidator typ = new JwtTypeValidator(type.typ());
        typ.setAllowEmpty(false);
        List<OAuth2TokenValidator<Jwt>> list = new ArrayList<>();
        list.add(typ);
        list.add(new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                aud -> aud != null && aud.stream().anyMatch(settings.audience()::contains)));
        for (String name : settings.requiredClaims()) {
            list.add(new JwtClaimValidator<>(name, Objects::nonNull));
        }
        return new DelegatingOAuth2TokenValidator<>(list);
    }
}
