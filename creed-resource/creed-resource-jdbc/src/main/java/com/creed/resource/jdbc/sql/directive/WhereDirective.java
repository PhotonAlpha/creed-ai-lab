package com.creed.resource.jdbc.sql.directive;

import freemarker.core.Environment;
import freemarker.template.TemplateDirectiveBody;
import freemarker.template.TemplateDirectiveModel;
import freemarker.template.TemplateException;
import freemarker.template.TemplateModel;
import freemarker.template.TemplateModelException;

import java.io.IOException;
import java.io.StringWriter;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code <@where> <#if a??>AND a = :a</#if> <#if b??>AND b = :b</#if> </@where>} - MyBatis' {@code <where>}:
 * writes {@code WHERE} only when a condition was rendered, and drops the leading {@code AND} / {@code OR} of the
 * first one. So every condition can be written the same way, and no {@code WHERE 1=1} is needed.
 */
public class WhereDirective implements TemplateDirectiveModel {

    private static final Pattern LEADING_OPERATOR = Pattern.compile("^(?i)(AND|OR)\\b\\s*");

    @Override
    public void execute(Environment env, @SuppressWarnings("rawtypes") Map params, TemplateModel[] loopVars,
                        TemplateDirectiveBody body) throws TemplateException, IOException {
        if (!params.isEmpty()) {
            throw new TemplateModelException("<@where> takes no parameters");
        }
        if (body == null) {
            return;
        }
        StringWriter conditions = new StringWriter();
        body.render(conditions);
        String rendered = LEADING_OPERATOR.matcher(conditions.toString().strip()).replaceFirst("");
        if (!rendered.isBlank()) {
            env.getOut().write("WHERE " + rendered + "\n");
        }
    }
}
