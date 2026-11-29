package com.creed.framework.tracker.logbook;

import com.creed.framework.tracker.RawExchange;
import com.creed.framework.tracker.TrackerContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.zalando.logbook.Correlation;
import org.zalando.logbook.ForwardingHttpRequest;
import org.zalando.logbook.HttpLogFormatter;
import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.HttpResponse;
import org.zalando.logbook.Origin;
import org.zalando.logbook.Precorrelation;
import org.zalando.logbook.Sink;

import java.io.IOException;
import java.io.Serial;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Logbook's sink, with every line telling where it comes from. One Logbook serves both sides - the servlet filter
 * (requests this application answers) and the HTTP clients (requests it makes: RestClient / RestTemplate / Apache
 * HttpClient) - and its default writer prints both on {@code org.zalando.logbook.Logbook} in the same shape, so an
 * outbound Jira call and the inbound request that caused it could not be told apart.
 *
 * <ul>
 *   <li>its own logger per direction: {@code creed.tracker.http.inbound} (Logbook's {@link Origin#REMOTE} - the caller
 *       is remote) and {@code creed.tracker.http.outbound} ({@link Origin#LOCAL}), at INFO;</li>
 *   <li>{@code sid=… direction=inbound peer=…} / {@code direction=outbound peer=…} in the message itself (the client
 *       address inbound, the called host outbound) - Splunk extracts key=value pairs from the text, it does not see the
 *       MDC unless the pattern prints it. With {@code logbook.format.style: json} the fields go into the JSON object
 *       instead.</li>
 * </ul>
 *
 * <p><b>Only inbound lines carry a sid</b> (2026-11-22, asked for): the journey is the requests the application
 * answers. An outbound call (RestTemplate / RestClient / Apache HttpClient) is the application's own work, often made
 * on another thread where the sid is not - it is found by traceId, like any other line of that work.
 *
 * <p>Inbound lines can carry more fields, from {@link InboundFields} plug-ins - computed on the raw servlet request /
 * response, since the headers Logbook hands this sink are already masked ({@code logbook.obfuscate.headers}). One
 * ships: {@link HeaderStatsFields} ({@code headerBytes=… headerCount=… cookies=…}). The raw exchange is the
 * {@link RawExchange} request attribute {@code HeaderStatsFilter} set: Logbook's request unwraps
 * ({@link ForwardingHttpRequest#delegate()}) down to its servlet {@code RemoteRequest}, an
 * {@code HttpServletRequestWrapper} - no ThreadLocal, so it is there whatever thread writes the line. Outbound lines
 * have none: they have no servlet exchange.
 *
 * <p>The sid is the MDC's when the request is written. A response can be written on another thread (an async request
 * completing), so the request's sid is remembered by correlation id until its response is written - bounded, a
 * response that never comes (the client's connection died) must not leak.
 */
public final class TrackingSink implements Sink {

    private static final Logger INBOUND = LoggerFactory.getLogger("creed.tracker.http.inbound");
    private static final Logger OUTBOUND = LoggerFactory.getLogger("creed.tracker.http.outbound");

    private static final int REMEMBERED = 4096;
    private static final Pattern WHITESPACE = Pattern.compile("\\s");

    private final HttpLogFormatter formatter;
    private final List<InboundFields> fields;
    private final Map<String, String> pending = Collections.synchronizedMap(new BoundedMap<>(REMEMBERED));

    public TrackingSink(HttpLogFormatter formatter) {
        this(formatter, List.of());
    }

    public TrackingSink(HttpLogFormatter formatter, List<InboundFields> fields) {
        this.formatter = formatter;
        this.fields = List.copyOf(fields);
    }

    /** Insertion-ordered, dropping the eldest entry past {@code max}. */
    private static final class BoundedMap<K, V> extends LinkedHashMap<K, V> {

        @Serial
        private static final long serialVersionUID = 1L;

        private final int max;

        BoundedMap(int max) {
            super(256, 0.75f, false);
            this.max = max;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > max;
        }
    }

    @Override
    public boolean isActive() {
        return INBOUND.isInfoEnabled() || OUTBOUND.isInfoEnabled();
    }

    @Override
    public void write(Precorrelation precorrelation, HttpRequest request) throws IOException {
        Logger log = logger(request);
        if (!log.isInfoEnabled()) {
            return;
        }
        String sid = null;
        Map<String, Object> extra = Map.of();
        if (inbound(request)) {
            sid = TrackerContext.current();
            if (sid != null) {
                pending.put(precorrelation.getId(), sid);
            }
            extra = extra(request, InboundFields::request);
        }
        String line = stamp(formatter.format(precorrelation, request), request, sid, extra);
        log.info(line);
    }

    @Override
    public void write(Correlation correlation, HttpRequest request, HttpResponse response) throws IOException {
        Logger log = logger(request);
        String remembered = pending.remove(correlation.getId());
        if (!log.isInfoEnabled()) {
            return;
        }
        String sid = null;
        Map<String, Object> extra = Map.of();
        if (inbound(request)) {
            sid = remembered == null ? TrackerContext.current() : remembered;
            extra = extra(request, InboundFields::response);
        }
        String line = stamp(formatter.format(correlation, response), request, sid, extra);
        log.info(line);
    }

    private interface Side {
        void add(InboundFields plugin, RawExchange exchange, Map<String, Object> fields);
    }

    /** The plug-ins' fields; one that throws loses its fields, never the line. */
    private Map<String, Object> extra(HttpRequest request, Side side) {
        RawExchange exchange = fields.isEmpty() ? null : rawExchange(request);
        if (exchange == null) {
            return Map.of();
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        for (InboundFields plugin : fields) {
            try {
                side.add(plugin, exchange, extra);
            } catch (RuntimeException e) {
                INBOUND.debug("{} failed", plugin.getClass().getName(), e);
            }
        }
        return extra;
    }

    /**
     * Logbook's FilteredHttpRequest -> CachingHttpRequest -> servlet RemoteRequest: unwrapped to the servlet request,
     * whose attributes are the container request's. {@code null} with no {@code HeaderStatsFilter} in front (or a
     * Logbook whose request is not a servlet one).
     */
    static RawExchange rawExchange(HttpRequest request) {
        HttpRequest current = request;
        // bounded: a delegate chain is a few links; a cycle must not hang a log line
        for (int i = 0; i < 16 && current instanceof ForwardingHttpRequest forwarding; i++) {
            current = forwarding.delegate();
        }
        return current instanceof HttpServletRequest servlet ? RawExchange.of(servlet) : null;
    }

    private static Logger logger(HttpRequest request) {
        return inbound(request) ? INBOUND : OUTBOUND;
    }

    private static boolean inbound(HttpRequest request) {
        return request.getOrigin() == Origin.REMOTE;
    }

    /**
     * Inbound: {@code sid=} first ({@code -} outside a journey), then the plug-ins' fields after {@code peer=}.
     * Outbound: no sid, no plug-in fields.
     */
    static String stamp(String formatted, HttpRequest request, String sid, Map<String, Object> extra) {
        boolean in = inbound(request);
        String direction = in ? "inbound" : "outbound";
        String peer = in ? request.getRemote() : request.getHost();
        String s = sid == null ? TrackerContext.NONE : sid;
        Map<String, Object> more = in ? extra : Map.of();
        StringBuilder line = new StringBuilder(formatted.length() + 128);
        if (formatted.startsWith("{")) {
            line.append('{');
            if (in) {
                line.append("\"sid\":\"").append(json(s)).append("\",");
            }
            line.append("\"direction\":\"").append(direction).append("\",\"peer\":\"").append(json(peer)).append("\",");
            more.forEach((key, value) -> {
                line.append('"').append(key).append("\":");
                if (value instanceof Number || value instanceof Boolean) {
                    line.append(value);
                } else {
                    line.append('"').append(json(String.valueOf(value))).append('"');
                }
                line.append(',');
            });
            return line.append(formatted, 1, formatted.length()).toString();
        }
        if (in) {
            line.append("sid=").append(s).append(' ');
        }
        line.append("direction=").append(direction).append(" peer=").append(plain(peer)).append(' ');
        more.forEach((key, value) -> line.append(key).append('=').append(plain(String.valueOf(value))).append(' '));
        return line.append(formatted).toString();
    }

    private static String json(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String plain(String value) {
        return value == null || value.isBlank() ? "-" : WHITESPACE.matcher(value).replaceAll("_");
    }
}
