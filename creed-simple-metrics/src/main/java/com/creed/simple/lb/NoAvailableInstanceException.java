package com.creed.simple.lb;

import lombok.Getter;
import org.apache.hc.core5.http.HttpException;

/**
 * Thrown by {@link LoadBalancerRoutePlanner} when a registered service-id has no alive instance (every one failed
 * the health check, or none is registered). A type of its own so a Camel {@code onException} can tell "the whole
 * cluster is down" apart from other protocol errors. HttpClient wraps it in a {@code ClientProtocolException}, so
 * match it as the cause.
 */
@Getter
public class NoAvailableInstanceException extends HttpException {

    private final String serviceId;

    public NoAvailableInstanceException(String serviceId) {
        super("No alive instances available for service '" + serviceId + "'");
        this.serviceId = serviceId;
    }
}
