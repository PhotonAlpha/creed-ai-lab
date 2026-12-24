package com.creed.metrics.env;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * Loads every module's own defaults from {@code META-INF/creed/<module>.yml}, so that adding the dependency is
 * enough. A module cannot ship an {@code application.yml} for this: only the first one on the classpath is read.
 *
 * <p>The files carry defaults only: they rank below every {@code application*.yml}. They bypass Spring Boot's
 * config-data pipeline, so {@code spring.config.*} and {@code spring.profiles.*} would have no effect in them;
 * those keys fail the startup, because an {@code on-profile} document would otherwise apply to every profile.
 */
public class ModuleYamlEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String LOCATION = "classpath*:META-INF/creed/*.yml";

    private static final List<String> UNSUPPORTED_PREFIXES = List.of("spring.config.", "spring.profiles.");

    private final Log log;

    /** The logging system is not initialised yet; Boot replays deferred logs once it is. */
    public ModuleYamlEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        this.log = logFactory.getLog(ModuleYamlEnvironmentPostProcessor.class);
    }

    /**
     * Must stay after ConfigDataEnvironmentPostProcessor: it appends application*.yml with addLast too, so
     * running before it would let the module defaults override the application.
     */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        try {
            Resource[] resources =
                    new PathMatchingResourcePatternResolver(application.getClassLoader()).getResources(LOCATION);
            for (Resource resource : resources) {
                List<PropertySource<?>> documents = loader.load("creed module defaults: " + resource.getURL(), resource);
                documents.forEach(document -> rejectUnsupportedKeys(document, resource));
                // Reversed: in a multi-document file the later document wins, as in application.yml.
                documents.reversed().forEach(environment.getPropertySources()::addLast);
                log.debug("Loaded module defaults from " + resource.getURL());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read module defaults " + LOCATION, e);
        }
    }

    private static void rejectUnsupportedKeys(PropertySource<?> document, Resource resource) {
        if (!(document instanceof EnumerablePropertySource<?> source)) {
            return;
        }
        for (String name : source.getPropertyNames()) {
            if (UNSUPPORTED_PREFIXES.stream().anyMatch(name::startsWith)) {
                throw new IllegalStateException("'" + name + "' is not supported in module defaults " + resource
                        + ": put profile-specific or imported configuration in the application's own yml");
            }
        }
    }
}
