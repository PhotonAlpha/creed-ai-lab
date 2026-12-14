package com.creed.resource.jdbc.sql.directive;

import freemarker.core.Environment;
import freemarker.template.TemplateDirectiveBody;
import freemarker.template.TemplateDirectiveModel;
import freemarker.template.TemplateException;
import freemarker.template.TemplateModel;

import java.io.IOException;
import java.util.Map;

/**
 * {@code <@column of=groupBy from={"STATUS": "o.status", "TIER": "c.tier"}/>} - writes the column the template
 * mapped the key to ({@link IdentifierWhitelist}). For what a parameter cannot be: a GROUP BY / SELECT column.
 */
public class ColumnDirective implements TemplateDirectiveModel {

    @Override
    public void execute(Environment env, @SuppressWarnings("rawtypes") Map params, TemplateModel[] loopVars,
                        TemplateDirectiveBody body) throws TemplateException, IOException {
        env.getOut().write(IdentifierWhitelist.resolve("column", params));
    }
}
