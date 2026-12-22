package com.creed.simple.web.logbook;

import org.zalando.logbook.Correlation;
import org.zalando.logbook.HttpRequest;
import org.zalando.logbook.HttpResponse;
import org.zalando.logbook.Precorrelation;
import org.zalando.logbook.core.SplunkHttpLogFormatter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Logbook's {@code splunk} style ({@code key=value ...}, one line) with two changes:
 * <ul>
 *   <li>{@code duration=317 ms} instead of {@code duration=317} on response lines, so the unit is on the line. Splunk's
 *       automatic key=value extraction stops at the space, so the {@code duration} field still comes out as a number;</li>
 *   <li>{@code splunk_rum_sid=<sid|NA>} right after {@code correlation=} on request and response lines, taken out of the
 *       line's attributes, where {@link SplunkRumSidExtractor} put it (so it is not printed a second time inside
 *       {@code attributes={...}}). Without the extractor the line has no such field.</li>
 * </ul>
 */
public class CreedSplunkHttpLogFormatter extends SplunkHttpLogFormatter {

    private static final String ATTRIBUTES = "attributes";

    @Override
    public Map<String, Object> prepare(Precorrelation precorrelation, HttpRequest request) throws IOException {
        return withSid(super.prepare(precorrelation, request));
    }

    @Override
    public Map<String, Object> prepare(Correlation correlation, HttpResponse response) throws IOException {
        Map<String, Object> content = super.prepare(correlation, response);
        content.put("duration", correlation.getDuration().toMillis() + " ms"); // same key: keeps its place
        return withSid(content);
    }

    private static Map<String, Object> withSid(Map<String, Object> content) {
        if (!(content.get(ATTRIBUTES) instanceof Map<?, ?> attributes)
                || !attributes.containsKey(SplunkRumSidExtractor.SID_KEY)) {
            return content;
        }
        Object sid = attributes.get(SplunkRumSidExtractor.SID_KEY);
        Map<Object, Object> others = new LinkedHashMap<>(attributes);
        others.remove(SplunkRumSidExtractor.SID_KEY);

        // after correlation=, so the two ids sit together at the start of the line, before headers / body
        Map<String, Object> ordered = new LinkedHashMap<>(content.size() + 1);
        content.forEach((key, value) -> {
            if (ATTRIBUTES.equals(key)) {
                if (!others.isEmpty()) {
                    ordered.put(key, others);
                }
                return;
            }
            ordered.put(key, value);
            if ("correlation".equals(key)) {
                ordered.put(SplunkRumSidExtractor.SID_KEY, sid);
            }
        });
        ordered.putIfAbsent(SplunkRumSidExtractor.SID_KEY, sid);
        return ordered;
    }
}
