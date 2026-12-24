package com.creed.metrics.env;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.DefaultResourceLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Starts a real SpringApplication, so the spring.factories registration and the order against application.yml are
 * covered too. The modules are jars built per test: files under src/test/resources would leak into every other test.
 */
class ModuleYamlEnvironmentPostProcessorTest {

    @TempDir
    Path dir;

    private final List<URL> classpath = new ArrayList<>();
    private URLClassLoader classLoader;
    private ConfigurableApplicationContext context;

    @AfterEach
    void close() throws IOException {
        if (context != null) {
            context.close();
        }
        if (classLoader != null) {
            classLoader.close();
        }
    }

    @Test
    void loadsTheDefaultsOfEveryModuleJar() throws IOException {
        module("order", "order.timeout: 5s");
        module("user", "user.cache.size: 100");

        run();

        assertThat(property("order.timeout")).isEqualTo("5s");
        assertThat(property("user.cache.size")).isEqualTo("100");
    }

    @Test
    void applicationYmlOverridesTheModule() throws IOException {
        module("order", "order:\n  timeout: 5s\n  retries: 3");
        application("application.yml", "order.timeout: 10s");

        run();

        assertThat(property("order.timeout")).isEqualTo("10s");
        assertThat(property("order.retries")).isEqualTo("3");
    }

    @Test
    void profileYmlAndCommandLineOverrideTheModule() throws IOException {
        module("order", "order:\n  timeout: 5s\n  retries: 3");
        application("application-dev.yml", "order.timeout: 20s");

        run("--spring.profiles.active=dev", "--order.retries=9");

        assertThat(property("order.timeout")).isEqualTo("20s");
        assertThat(property("order.retries")).isEqualTo("9");
    }

    @Test
    void placeholdersResolveAgainstTheApplication() throws IOException {
        module("order", "order.url: ${order.host:localhost}/api");
        application("application.yml", "order.host: orders.internal");

        run();

        assertThat(property("order.url")).isEqualTo("orders.internal/api");
    }

    @Test
    void laterDocumentWinsInAMultiDocumentFile() throws IOException {
        module("order", "order.timeout: 5s\n---\norder.timeout: 7s");

        run();

        assertThat(property("order.timeout")).isEqualTo("7s");
    }

    @Test
    void startsWithoutAnyModuleFile() {
        run();

        assertThat(context.getEnvironment().getPropertySources())
                .noneMatch(source -> source.getName().startsWith("creed module defaults"));
    }

    @Test
    void failsOnAProfileSpecificDocument() throws IOException {
        module("order", "order.timeout: 5s\n---\nspring.config.activate.on-profile: prod\norder.timeout: 60s");

        assertThatThrownBy(this::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.config.activate.on-profile")
                .hasMessageContaining("order.yml");
    }

    @Test
    void failsOnAnImport() throws IOException {
        module("order", "spring.config.import:\n  - classpath:other.yml");

        assertThatThrownBy(this::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.config.import");
    }

    private void module(String name, String yaml) throws IOException {
        Path jar = dir.resolve(name + ".jar");
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(out)) {
            // Directory entries as Maven writes them: the classpath*: wildcard finds the files through them.
            for (String entry : List.of("META-INF/", "META-INF/creed/")) {
                zip.putNextEntry(new JarEntry(entry));
                zip.closeEntry();
            }
            zip.putNextEntry(new JarEntry("META-INF/creed/" + name + ".yml"));
            zip.write(yaml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        classpath.add(jar.toUri().toURL());
    }

    private void application(String file, String yaml) throws IOException {
        Path classes = Files.createDirectories(dir.resolve("classes"));
        Files.writeString(classes.resolve(file), yaml);
        classpath.add(classes.toUri().toURL());
    }

    private void run(String... args) {
        classLoader = new URLClassLoader(classpath.toArray(URL[]::new), getClass().getClassLoader());
        SpringApplication application = new SpringApplication(new DefaultResourceLoader(classLoader), App.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(Map.of("spring.main.banner-mode", "off"));
        context = application.run(args);
    }

    private String property(String name) {
        return context.getEnvironment().getProperty(name);
    }

    /** No auto-configuration: only the environment is under test. */
    @Configuration(proxyBeanMethods = false)
    static class App {
    }
}
