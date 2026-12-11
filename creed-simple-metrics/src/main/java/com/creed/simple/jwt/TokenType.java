package com.creed.simple.jwt;

/**
 * The kinds of JWT this service issues. Each has its own {@code aud} / {@code ttl} / required claims
 * ({@code creed.jwt.types.<type>}) and its own {@code typ} header, which {@link JwtVerifier} checks: a service token
 * presented where an access token is expected is refused before any claim is read (RFC 8725 §3.11, explicit typing).
 */
public enum TokenType {

    /** A caller's access token; {@code typ} per RFC 9068. */
    ACCESS("at+jwt"),

    /** Service-to-service call; short-lived, {@code sub} = the calling service. */
    SERVICE("service+jwt");

    private final String typ;

    TokenType(String typ) {
        this.typ = typ;
    }

    /** The JOSE {@code typ} header of this type's tokens. */
    public String typ() {
        return typ;
    }
}
