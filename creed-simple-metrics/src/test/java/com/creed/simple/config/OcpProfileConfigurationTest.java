package com.creed.simple.config;

import com.creed.simple.jwt.JwtProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.client.discovery.simple.SimpleDiscoveryProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the application ends up with on OpenShift: application.yml + application-ocp.yml (jar) + the ConfigMap's
 * application-ocp.yml - read from openshift-learning/manifests/simple-metrics/base/configmap.yaml itself, so the
 * manifest and this check cannot drift apart. Config data only: no beans, no web server, no cluster.
 */
class OcpProfileConfigurationTest {

    private static final Path CONFIG_MAP = Path.of("openshift-learning/manifests/simple-metrics/base/configmap.yaml");

    @Configuration(proxyBeanMethods = false)
    static class NoBeans {
    }

    @TempDir
    Path mounted;

    /** The module dir under Maven, the repo root in an IDE. */
    private static Path configMapFile() {
        Path fromModule = Path.of("..").resolve(CONFIG_MAP);
        return Files.exists(fromModule) ? fromModule : CONFIG_MAP;
    }

    /** The ConfigMap's data key written where the Deployment mounts it (here: a temp dir). */
    private Path mountConfigMap() throws IOException {
        Map<String, Object> cm = new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(configMapFile()));
        @SuppressWarnings("unchecked")
        Map<String, String> data = (Map<String, String>) cm.get("data");
        Files.writeString(mounted.resolve("application-ocp.yml"), data.get("application-ocp.yml"));
        return mounted;
    }

    private static ConfigurableApplicationContext start(String profiles, Path configDir) {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(NoBeans.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false);
        String location = configDir == null ? "" : "--spring.config.additional-location=optional:file:" + configDir + "/";
        // the three variables deployment.yaml sets
        return builder.run("--spring.profiles.active=" + profiles, location, "--spring.cloud.config.enabled=false");
    }

    @Test
    void onOpenShiftTheStaticRegistryIsEmptyAndTheMountsAreAbsolute() throws IOException {
        try (ConfigurableApplicationContext ctx = start("ocp,prometheus", mountConfigMap())) {
            ConfigurableEnvironment env = ctx.getEnvironment();
            Binder binder = Binder.get(env);

            SimpleDiscoveryProperties simple = binder
                    .bind("spring.cloud.discovery.client.simple", SimpleDiscoveryProperties.class).get();
            assertThat(simple.getInstances()).as("localhost list replaced by []")
                    .allSatisfy((service, instances) -> assertThat(instances).isEmpty());

            assertThat(env.getProperty("creed.rootPath")).isEqualTo("/etc/creed/pki");
            assertThat(env.getProperty("creed.mod-cluster.enabled", Boolean.class)).isFalse();
            assertThat(env.getProperty("creed.lb.tls-server-name")).isEqualTo("{serviceId}.{namespace}.svc");
            assertThat(env.getProperty("creed.lb.sticky.metadata-key")).isEqualTo("statefulset.kubernetes.io/pod-name");
            assertThat(binder.bind("spring.cloud.kubernetes.discovery.service-labels",
                    org.springframework.boot.context.properties.bind.Bindable.mapOf(String.class, String.class)).get())
                    .as("bracketed key: the slash survives").containsEntry("creed.io/discovery", "true");
            assertThat(env.getProperty("management.server.port", Integer.class)).isEqualTo(8097);
            assertThat(env.getProperty("management.endpoints.web.exposure.include"))
                    .isEqualTo("health,info,prometheus,metrics");
        }
    }

    @Test
    void theConfigMapOverridesTheJarKeyByKey() throws IOException {
        try (ConfigurableApplicationContext ctx = start("ocp,prometheus", mountConfigMap())) {
            ConfigurableEnvironment env = ctx.getEnvironment();
            assertThat(env.getProperty("creed.jwt.issuer"))
                    .isEqualTo("https://simple-metrics-creed-lab.apps-crc.testing/simple");
            assertThat(env.getProperty("management.tracing.sampling.probability", Double.class)).isEqualTo(0.1);
            JwtProperties jwt = Binder.get(env).bind("creed.jwt", JwtProperties.class).get();
            assertThat(jwt.issuer()).as("binds whole, both types configured")
                    .isEqualTo("https://simple-metrics-creed-lab.apps-crc.testing/simple");
        }
    }

    @Test
    void withoutTheConfigMapTheIssuerIsMissingAndSaysSo() {
        try (ConfigurableApplicationContext ctx = start("ocp,prometheus", null)) {
            assertThatThrownBy(() -> ctx.getEnvironment().getProperty("creed.jwt.issuer"))
                    .hasMessageContaining("CREED_JWT_ISSUER");
        }
    }

    @Test
    void localRunsKeepTheStaticRegistryAndTheRepoRelativePki() {
        try (ConfigurableApplicationContext ctx = start("local", null)) {
            ConfigurableEnvironment env = ctx.getEnvironment();
            SimpleDiscoveryProperties simple = Binder.get(env)
                    .bind("spring.cloud.discovery.client.simple", SimpleDiscoveryProperties.class).get();
            assertThat(simple.getInstances().get("payment-resource")).hasSize(2);
            assertThat(env.getProperty("creed.rootPath")).isEqualTo(".support/scripts/pki");
        }
    }
}
