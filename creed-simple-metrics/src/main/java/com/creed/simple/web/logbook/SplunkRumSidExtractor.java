package com.creed.simple.web.logbook;

import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.HttpResponse;
import org.zalando.logbook.attributes.AttributeExtractor;
import org.zalando.logbook.attributes.HttpAttributes;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Puts the browser's Splunk RUM session id - cookie {@code _splunk_rum_sid} of the request - on the request and the
 * response line as attribute {@link #SID_KEY}, {@value #NONE} when the request has no such cookie.
 * {@link CreedSplunkHttpLogFormatter} prints it as {@code splunk_rum_sid=}.
 *
 * <p>An {@link AttributeExtractor}, not a servlet filter + MDC: Logbook hands it the request for the response line too
 * ({@code extract(request, response)}), and a formatter alone sees no request there. The id travels with the message,
 * so no thread-local and no extra filter. Outbound calls (hc5) are their own requests: they get the browser's id only
 * if that call itself carries the cookie, otherwise {@value #NONE}.
 *
 * <p>A value that is not a plain token ({@link #SID}) counts as missing: it goes onto a {@code key=value} line and must
 * not be able to forge fields there.
 */
public class SplunkRumSidExtractor implements AttributeExtractor {

    /** The attribute, and the field name on the line. */
    public static final String SID_KEY = "splunk_rum_sid";

    /** Printed when the request has no (usable) RUM cookie. */
    public static final String NONE = "NA";

    private static final Pattern SID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final String cookie;

    public SplunkRumSidExtractor(String cookie) {
        this.cookie = cookie;
    }

    @Override
    public HttpAttributes extract(HttpRequest request) {
        return HttpAttributes.of(SID_KEY, sid(request));
    }

    @Override
    public HttpAttributes extract(HttpRequest request, HttpResponse response) {
        return HttpAttributes.of(SID_KEY, sid(request));
    }

    String sid(HttpRequest request) {
        List<String> headers = request.getHeaders().get("Cookie"); // Logbook's headers ignore case
        if (headers == null) {
            return NONE;
        }
        for (String header : headers) {
            for (String pair : header.split(";")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && pair.substring(0, eq).trim().equals(cookie)) {
                    String value = pair.substring(eq + 1).trim();
                    return SID.matcher(value).matches() ? value : NONE;
                }
            }
        }
        return NONE;
    }
}
