package com.creed.resource.security.jwt;

/**
 * The kinds of JWT this service issues. Each has its own {@code aud} / {@code ttl} / required claims
 * ({@code creed.jwt.types.<type>}) and its own {@code typ} header, which {@link JwtVerifier} checks: a token of another
 * type presented where an access token is expected is refused before any claim is read (RFC 8725 §3.11, explicit
 * typing).
 *
 * <p>Only user access tokens here. Same shape as creed-simple-metrics' {@code com.creed.simple.jwt}, which also has a
 * {@code SERVICE} type: a new type is an enum constant, a {@code creed.jwt.types.<type>} block and an
 * {@link AbstractJwtIssuer} subclass.
 */
public enum TokenType {

    /** A user's access token; {@code typ} per RFC 9068. */
    ACCESS("at+jwt");

    private final String typ;

    TokenType(String typ) {
        this.typ = typ;
    }

    /** The JOSE {@code typ} header of this type's tokens. */
    public String typ() {
        return typ;
    }
}
