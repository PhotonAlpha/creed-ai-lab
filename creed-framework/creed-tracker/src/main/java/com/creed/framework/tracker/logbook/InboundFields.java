package com.creed.framework.tracker.logbook;

import com.creed.framework.tracker.RawExchange;

import java.util.Map;

/**
 * Extra {@code key=value} fields on {@link TrackingSink}'s inbound lines, computed from the RAW servlet request /
 * response that {@code HeaderStatsFilter} kept (Logbook's own headers are already masked). Every bean of this type is picked up, in {@code @Order}; with
 * none, the sink prints exactly what it did before - so a plug-in is switched off by its property and removed by
 * deleting its class and bean, nothing else changes.
 *
 * <p>Values are printed as they are: a {@link Number} or {@link Boolean} stays bare in JSON, anything else is quoted.
 * Keys must be plain words - they are not escaped.
 */
public interface InboundFields {

    /** Fields for the request line, added to {@code fields} in print order. */
    default void request(RawExchange exchange, Map<String, Object> fields) {
    }

    /** Fields for the response line - possibly written on another thread; the exchange travels with the request. */
    default void response(RawExchange exchange, Map<String, Object> fields) {
    }
}
