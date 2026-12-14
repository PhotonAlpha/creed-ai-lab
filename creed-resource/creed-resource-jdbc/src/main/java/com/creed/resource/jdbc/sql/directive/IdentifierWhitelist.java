package com.creed.resource.jdbc.sql.directive;

import freemarker.template.TemplateHashModelEx;
import freemarker.template.TemplateModel;
import freemarker.template.TemplateModelException;
import freemarker.template.TemplateModelIterator;
import freemarker.template.TemplateScalarModel;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The shared half of {@code <@column>} and {@code <@orderBy>}: a column or alias cannot be a bind parameter, so the
 * template maps a requested KEY to a SQL identifier it wrote itself: {@code of=sort! from={"created": "o.created_at"}
 * default="created"}. The request only ever chooses among the template's own identifiers; an unknown key is an error,
 * not a fallback, so a mistake shows instead of silently sorting by something else.
 */
final class IdentifierWhitelist {

    /** what a template may map to: {@code col}, {@code t.col} - no spaces, quotes, parentheses or comments */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");

    private IdentifierWhitelist() {
    }

    static String resolve(String directive, Map<?, ?> params) throws TemplateModelException {
        Map<String, String> allowed = hash(directive, params.get("from"));
        String key = string(params.get("of"));
        if (key == null || key.isEmpty()) {
            key = string(params.get("default"));
            if (key == null) {
                throw new TemplateModelException("<@" + directive + "> got no `of` and has no `default`");
            }
        }
        String identifier = allowed.get(key);
        if (identifier == null) {
            throw new TemplateModelException("<@" + directive + "> `" + key + "` is not one of " + allowed.keySet());
        }
        return identifier;
    }

    static String string(Object model) throws TemplateModelException {
        if (model == null) {
            return null;
        }
        if (model instanceof TemplateScalarModel scalar) {
            return scalar.getAsString();
        }
        throw new TemplateModelException("expected a string, got " + model.getClass().getSimpleName());
    }

    private static Map<String, String> hash(String directive, Object model) throws TemplateModelException {
        if (!(model instanceof TemplateHashModelEx hash)) {
            throw new TemplateModelException("<@" + directive + "> needs `from`, a hash of key -> column");
        }
        Map<String, String> allowed = new LinkedHashMap<>();
        TemplateModelIterator keys = hash.keys().iterator();
        while (keys.hasNext()) {
            TemplateModel keyModel = keys.next();
            String key = string(keyModel);
            String identifier = string(hash.get(key));
            if (identifier == null || !IDENTIFIER.matcher(identifier).matches()) {
                throw new TemplateModelException("<@" + directive + "> maps `" + key + "` to `" + identifier
                        + "`, not a plain [table.]column");
            }
            allowed.put(key, identifier);
        }
        return allowed;
    }
}
