package com.creed.simple.web.filter;

import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A list of name globs - {@code *} = any run of characters (none included), {@code ?} = exactly one, everything else
 * literal ({@code .}, {@code -}, {@code [} included) - matched against a whole name. Shared by {@link CookieWhitelist}
 * and {@link HeaderWhitelist}.
 */
public final class NamePatterns {

    private final List<String> globs;
    private final List<Pattern> patterns;

    private NamePatterns(List<String> globs, boolean ignoreCase) {
        this.globs = globs;
        this.patterns = globs.stream().map(g -> glob(g, ignoreCase)).toList();
    }

    /** Blank entries are skipped, duplicates and surrounding spaces removed. */
    public static NamePatterns of(Collection<String> globs, boolean ignoreCase) {
        return new NamePatterns(clean(globs), ignoreCase);
    }

    public List<String> globs() {
        return globs;
    }

    public boolean isEmpty() {
        return globs.isEmpty();
    }

    public boolean matches(String name) {
        if (name == null) {
            return false;
        }
        for (Pattern p : patterns) {
            if (p.matcher(name).matches()) {
                return true;
            }
        }
        return false;
    }

    /** {@code "rum_*"} -> {@code \Qrum_\E.*} */
    static Pattern glob(String glob, boolean ignoreCase) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*' || c == '?') {
                if (!literal.isEmpty()) {
                    regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '*' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (!literal.isEmpty()) {
            regex.append(Pattern.quote(literal.toString()));
        }
        return Pattern.compile(regex.toString(), ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
    }

    static List<String> clean(Collection<String> values) {
        if (values == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String v : values) {
            if (StringUtils.hasText(v)) {
                out.add(v.trim());
            }
        }
        return List.copyOf(out);
    }

    @Override
    public String toString() {
        return globs.toString();
    }
}
