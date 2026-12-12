package com.creed.resource.security.web;

import org.springframework.security.core.AuthenticationException;

/** A bearer token was presented and failed verification; the message says why (signature, exp, aud, typ ...). */
public class InvalidAccessTokenException extends AuthenticationException {

    public InvalidAccessTokenException(String message, Throwable cause) {
        super(message, cause);
    }
}
