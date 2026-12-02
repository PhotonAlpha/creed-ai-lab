package com.creed.simple.web.filter;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The header names {@link HeaderWhitelistFilter} lets through: one list for the request, one for the response. Globs
 * ({@link NamePatterns}), always case-insensitive - HTTP field names are (RFC 9110 §5.1).
 *
 * <p>Some headers are kept whatever the lists say:
 * <ul>
 *   <li>message framing - {@code Content-Type}, {@code Content-Length}, {@code Transfer-Encoding},
 *       {@code Content-Encoding}: without them a body cannot be read or written correctly;</li>
 *   <li>{@code Host} (request);</li>
 *   <li>{@code Cookie} / {@code Set-Cookie}: the cookie whitelist's business ({@link CookieSanitizingFilter}).</li>
 * </ul>
 *
 * <p>{@link #disabled()} lets everything through.
 */
public final class HeaderWhitelist {

    static final Set<String> ALWAYS_REQUEST = Set.of("host", "content-type", "content-length", "transfer-encoding",
            "content-encoding", "cookie");
    static final Set<String> ALWAYS_RESPONSE = Set.of("content-type", "content-length", "transfer-encoding",
            "content-encoding", "set-cookie");

    private static final HeaderWhitelist DISABLED = new HeaderWhitelist(false, List.of(), List.of());

    private final boolean enabled;
    private final NamePatterns request;
    private final NamePatterns response;

    /**
     * @param enabled  off: no filtering at all
     * @param request  request header names business code may see, as globs
     * @param response response header names that may leave, as globs
     */
    public HeaderWhitelist(boolean enabled, Collection<String> request, Collection<String> response) {
        this.enabled = enabled;
        this.request = NamePatterns.of(request, true);
        this.response = NamePatterns.of(response, true);
    }

    public static HeaderWhitelist disabled() {
        return DISABLED;
    }

    public boolean enabled() {
        return enabled;
    }

    public List<String> request() {
        return request.globs();
    }

    public List<String> response() {
        return response.globs();
    }

    /** May business code see this request header? Always true when disabled. */
    public boolean allowsRequest(String name) {
        return !enabled || name != null && (ALWAYS_REQUEST.contains(lower(name)) || request.matches(name));
    }

    /** May this response header leave? Always true when disabled. */
    public boolean allowsResponse(String name) {
        return !enabled || name != null && (ALWAYS_RESPONSE.contains(lower(name)) || response.matches(name));
    }

    private static String lower(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return enabled ? "HeaderWhitelist[request=" + request + ", response=" + response + "]" : "HeaderWhitelist[disabled]";
    }
}
