package com.creed.resource.jdbc.sql.directive;

import freemarker.core.Environment;
import freemarker.template.TemplateDirectiveBody;
import freemarker.template.TemplateDirectiveModel;
import freemarker.template.TemplateException;
import freemarker.template.TemplateModel;
import freemarker.template.TemplateModelException;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;

/**
 * {@code <@orderBy of=sort! from={"created": "o.created_at", "amount": "o.amount"} default="created"
 * direction=direction!/>} - writes {@code o.created_at DESC}. The column through {@link IdentifierWhitelist}; the
 * direction only {@code asc} / {@code desc} (any case, default {@code ASC}), anything else an error.
 */
public class OrderByDirective implements TemplateDirectiveModel {

    @Override
    public void execute(Environment env, @SuppressWarnings("rawtypes") Map params, TemplateModel[] loopVars,
                        TemplateDirectiveBody body) throws TemplateException, IOException {
        String column = IdentifierWhitelist.resolve("orderBy", params);
        String direction = IdentifierWhitelist.string(params.get("direction"));
        if (direction == null || direction.isEmpty()) {
            direction = "ASC";
        }
        direction = direction.toUpperCase(Locale.ROOT);
        if (!direction.equals("ASC") && !direction.equals("DESC")) {
            throw new TemplateModelException("<@orderBy> direction `" + direction + "` is not asc / desc");
        }
        env.getOut().write(column + " " + direction);
    }
}
