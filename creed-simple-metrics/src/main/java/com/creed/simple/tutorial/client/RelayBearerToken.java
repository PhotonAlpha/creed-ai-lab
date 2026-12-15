package com.creed.simple.tutorial.client;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an {@link ArtisanClient} method that sends the caller's {@code Authorization: Bearer ...} on to
 * the remote system; {@link ArtisanHeaders} relays it for these methods only.
 *
 * <p>Opt-in per method, not per client: a user token should reach only the calls that need the user's
 * identity. A marker rather than a method-name check, so the rule is visible on the interface and
 * survives a rename.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RelayBearerToken {
}
