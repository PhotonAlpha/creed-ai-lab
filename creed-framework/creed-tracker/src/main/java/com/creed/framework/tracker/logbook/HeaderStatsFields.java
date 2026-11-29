package com.creed.framework.tracker.logbook;

import com.creed.framework.tracker.HeaderStats;
import com.creed.framework.tracker.RawExchange;

import java.util.Map;

/**
 * {@code headerBytes=… headerCount=… cookies=…} on inbound lines (2026-11-28, asked for; the count 2026-11-29): the
 * request's header size, header lines and the cookies it sent, measured by {@code HeaderStatsFilter} before any filter
 * ran; the response's, measured on the raw response when its line is written, and its {@code Set-Cookie} count. Tomcat refuses either side over 8KB by default,
 * which is what the figure is for. See {@link HeaderStats} for how it is counted.
 *
 * <p>A plug-in: {@code creed.tracker.logbook.header-stats.enabled=false} turns it off; deleting this class and its
 * bean in {@code TrackerAutoConfiguration} removes it ({@link HeaderStats} stays - the response-header WARN uses it).
 */
public class HeaderStatsFields implements InboundFields {

    @Override
    public void request(RawExchange exchange, Map<String, Object> fields) {
        put(exchange.requestHeaders(), fields);
    }

    @Override
    public void response(RawExchange exchange, Map<String, Object> fields) {
        put(exchange.responseHeaders(), fields);
    }

    private static void put(HeaderStats stats, Map<String, Object> fields) {
        fields.put("headerBytes", stats.bytes());
        fields.put("headerCount", stats.count());
        fields.put("cookies", stats.cookies());
    }
}
