package com.creed.resource.jdbc.config;

import com.creed.resource.jdbc.sql.SqlTemplateLint;
import com.creed.resource.jdbc.sql.SqlTemplates;
import com.creed.resource.jdbc.sql.directive.ColumnDirective;
import com.creed.resource.jdbc.sql.directive.OrderByDirective;
import com.creed.resource.jdbc.sql.directive.WhereDirective;
import freemarker.core.TemplateClassResolver;
import freemarker.ext.beans.BeansWrapper;
import freemarker.template.Configuration;
import freemarker.template.DefaultObjectWrapperBuilder;
import freemarker.template.TemplateExceptionHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.io.support.ResourcePatternUtils;
import org.springframework.ui.freemarker.SpringTemplateLoader;

import java.nio.charset.StandardCharsets;

/**
 * A FreeMarker {@link Configuration} that renders SQL, nothing else - deliberately not Boot's (MVC view) one.
 *
 * <p>Locked down, because a template is code that runs with the database's credentials:
 * <ul>
 *   <li>no {@code ?new} / {@code ?api}, and the object wrapper exposes no Java methods - a template sees the values
 *       of the parameter map, it cannot call into them;</li>
 *   <li>errors are thrown, never written into the output (the default handlers would put an error text into the
 *       SQL);</li>
 *   <li>no localized lookup ({@code search_zh_CN.ftl} is never tried) and the number format is {@code computer} - in
 *       case a number is ever rendered, it is {@code 1000}, not {@code 1,000}.</li>
 * </ul>
 * The rule that matters most - values are bound as {@code :name}, never interpolated - is not something FreeMarker
 * can enforce; {@link SqlTemplateLint} does, at startup.
 */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
public class SqlTemplateConfiguration {

    @Bean
    public Configuration sqlFreemarker(SqlTemplateProperties properties, ResourceLoader resourceLoader) {
        Configuration cfg = new Configuration(Configuration.VERSION_2_3_34);
        cfg.setTemplateLoader(new SpringTemplateLoader(resourceLoader, properties.location()));
        cfg.setDefaultEncoding(StandardCharsets.UTF_8.name());
        cfg.setLocalizedLookup(false);
        cfg.setTemplateExceptionHandler(TemplateExceptionHandler.RETHROW_HANDLER);
        cfg.setLogTemplateExceptions(false);          // SqlTemplates rethrows with the template name; no double logging
        cfg.setWrapUncheckedExceptions(true);
        cfg.setFallbackOnNullLoopVariable(false);
        cfg.setNumberFormat("computer");
        cfg.setAPIBuiltinEnabled(false);
        cfg.setNewBuiltinClassResolver(TemplateClassResolver.ALLOWS_NOTHING_RESOLVER);

        DefaultObjectWrapperBuilder wrapper = new DefaultObjectWrapperBuilder(Configuration.VERSION_2_3_34);
        wrapper.setExposureLevel(BeansWrapper.EXPOSE_NOTHING);
        cfg.setObjectWrapper(wrapper.build());

        if (properties.templateUpdateDelay() == null) {
            cfg.setTemplateUpdateDelayMilliseconds(Long.MAX_VALUE);
        } else {
            cfg.setTemplateUpdateDelayMilliseconds(properties.templateUpdateDelay().toMillis());
        }

        cfg.setSharedVariable("where", new WhereDirective());
        cfg.setSharedVariable("column", new ColumnDirective());
        cfg.setSharedVariable("orderBy", new OrderByDirective());
        return cfg;
    }

    @Bean
    SqlTemplates sqlTemplates(Configuration sqlFreemarker, SqlTemplateProperties properties,
                              ResourceLoader resourceLoader) {
        // fails startup on a template that interpolates: the same check SqlTemplateLintTest runs in the build
        SqlTemplateLint.check(ResourcePatternUtils.getResourcePatternResolver(resourceLoader), properties.location());
        return new SqlTemplates(sqlFreemarker);
    }
}
