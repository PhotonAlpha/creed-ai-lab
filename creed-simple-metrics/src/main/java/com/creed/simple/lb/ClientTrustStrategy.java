package com.creed.simple.lb;

import org.apache.hc.core5.ssl.TrustStrategy;

/**
 * Which server certificates an outbound pool accepts <em>before</em> the truststore is consulted. One of the three
 * pluggable parts of {@link ClientTlsPolicy}: register a bean of this type to replace it. With no bean,
 * {@link #STRICT}.
 *
 * <p>Same contract as hc5's {@link TrustStrategy}: {@code true} = trusted, the truststore is skipped; {@code false} =
 * no opinion, the bundle's truststore decides. So a strategy can only widen trust, never narrow it. A type of our own
 * so that no library's {@code TrustStrategy} bean is picked up as ours; adapt one with a method reference
 * ({@code TrustSelfSignedStrategy.INSTANCE::isTrusted}).
 */
@FunctionalInterface
public interface ClientTrustStrategy extends TrustStrategy {

    /** No opinion on any chain: the bundle's truststore (the Creed CA) alone decides. */
    ClientTrustStrategy STRICT = (chain, authType) -> false;
}
