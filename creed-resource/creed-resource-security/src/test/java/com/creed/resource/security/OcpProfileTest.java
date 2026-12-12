package com.creed.resource.security;

import com.creed.resource.security.api.DevTokenController;
import com.creed.resource.security.jwt.AccessTokenIssuer;
import com.creed.resource.security.jwt.JwtProperties;
import com.creed.resource.security.jwt.JwtVerifier;
import com.creed.resource.security.jwt.TokenType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Profile {@code ocp} wired the way the pod is: the manifests' own ConfigMap ({@code application-ocp.yml} extracted from
 * {@code configmap.yaml}) as additional location, the password as a configtree file, {@code jwt-keystore.p12} in the
 * PKI directory - temp directories instead of {@code /etc/creed/*}. Also checks the Deployment against what the profile
 * reads, so a renamed mount or Secret key fails here, not in the cluster.
 */
class OcpProfileTest {

    static final Path MANIFESTS = Path.of("../../openshift-learning/manifests/resource-security/base");

    @TempDir
    Path dir;

    Path config;
    Path secrets;
    Path pki;

    @BeforeEach
    void podLayout() throws Exception {
        config = Files.createDirectories(dir.resolve("config"));
        secrets = Files.createDirectories(dir.resolve("secrets"));
        pki = Files.createDirectories(dir.resolve("pki"));
        Files.writeString(config.resolve("application-ocp.yml"), configMapData().get("application-ocp.yml"));
        try (InputStream keystore = new ClassPathResource("jwt-test-keystore.p12").getInputStream()) {
            Files.copy(keystore, pki.resolve("jwt-keystore.p12"));
        }
    }

    ConfigurableApplicationContext start(String... extraArgs) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.profiles.active=ocp",
                "--spring.config.additional-location=optional:file:" + config + "/",
                "--CREED_CONFIG_SECRETS_DIR=" + secrets + "/",
                "--CREED_PKI_DIR=" + pki,
                // the test keystore's alias; the ConfigMap names the cluster key's
                "--spring.ssl.bundle.jks.creed-security-jwt.key.alias=creed-security-jwt-test",
                "--server.port=0",
                "--otel.sdk.disabled=true"));
        args.addAll(List.of(extraArgs));
        return new SpringApplicationBuilder(CreedResourceSecurityApplication.class).run(args.toArray(String[]::new));
    }

    @Test
    void startsWithConfigMapAndSecretAndSignsWithTheMountedKey() throws Exception {
        Files.writeString(secrets.resolve("CREED_SECURITY_JWT_KEYSTORE_PASSWORD"), "test-only");

        try (ConfigurableApplicationContext context = start()) {
            JwtProperties properties = context.getBean(JwtProperties.class);
            assertThat(properties.issuer()).isEqualTo("https://resource-security-creed-lab.apps-crc.testing/api/security");

            Jwt token = context.getBean(AccessTokenIssuer.class).issue("ops", List.of("actuator"));
            assertThat(context.getBean(JwtVerifier.class).verify(TokenType.ACCESS, token.getTokenValue()).getSubject())
                    .isEqualTo("ops");
            assertThat(context.getBeanNamesForType(DevTokenController.class)).isEmpty();
        }
    }

    @Test
    void secretFileWithATrailingNewlineStillWorks() throws Exception {
        // `oc create secret --from-file` of a file written with echo keeps the newline
        Files.writeString(secrets.resolve("CREED_SECURITY_JWT_KEYSTORE_PASSWORD"), "test-only\n");

        try (ConfigurableApplicationContext context = start()) {
            assertThat(context.getBean(AccessTokenIssuer.class).issue("ops", List.of("actuator"))).isNotNull();
        }
    }

    @Test
    void withoutThePasswordStartupFailsNamingIt() {
        // no configtree file: application.yml's `changeit` must not be used on OpenShift. The binder keeps the
        // unresolvable placeholder as literal text, so the keystore itself refuses - JwtConfiguration names the cause.
        // (In the pod the Deployment's explicit Secret item stops it even earlier, at mount time.)
        assertThatThrownBy(this::start)
                .hasStackTraceContaining("Cannot open the JWT signing key")
                .hasStackTraceContaining("CREED_SECURITY_JWT_KEYSTORE_PASSWORD");
    }

    @Test
    void deploymentMountsWhatTheProfileReads() throws Exception {
        Map<String, Object> deployment = yaml(MANIFESTS.resolve("deployment.yaml"));
        Map<String, Object> pod = map(map(map(deployment, "spec"), "template"), "spec");
        Map<String, Object> container = list(pod, "containers").getFirst();

        assertThat(list(container, "env"))
                .contains(Map.of("name", "SPRING_PROFILES_ACTIVE", "value", "ocp"))
                .contains(Map.of("name", "SPRING_CONFIG_ADDITIONAL_LOCATION", "value", "optional:file:/etc/creed/config/"))
                .noneMatch(e -> String.valueOf(e.get("value")).contains("dev-token"));
        assertThat(list(container, "volumeMounts")).extracting(m -> m.get("mountPath"))
                .contains("/etc/creed/config", "/etc/creed/secrets", "/etc/creed/pki");

        Map<String, Map<String, Object>> volumes = new java.util.HashMap<>();
        list(pod, "volumes").forEach(v -> volumes.put((String) v.get("name"), v));
        assertThat(map(volumes.get("app-config"), "configMap").get("name")).isEqualTo("resource-security-config");
        assertThat(list(map(volumes.get("jwt-key"), "secret"), "items"))
                .containsExactly(Map.of("key", "jwt-keystore.p12", "path", "jwt-keystore.p12"));
        assertThat(map(volumes.get("passwords"), "secret").get("secretName")).isEqualTo("resource-security-passwords");
        assertThat(list(map(volumes.get("passwords"), "secret"), "items")).containsExactly(Map.of(
                "key", "CREED_SECURITY_JWT_KEYSTORE_PASSWORD", "path", "CREED_SECURITY_JWT_KEYSTORE_PASSWORD"));
    }

    @Test
    void routeHostIsTheIssuersHost() throws Exception {
        String host = (String) map(yaml(MANIFESTS.resolve("route.yaml")), "spec").get("host");
        assertThat(configMapData().get("application-ocp.yml")).contains("issuer: https://" + host + "/api/security");
    }

    static Map<String, String> configMapData() throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, String> data = (Map<String, String>) yaml(MANIFESTS.resolve("configmap.yaml")).get("data");
        return data;
    }

    static Map<String, Object> yaml(Path file) throws Exception {
        try (InputStream in = Files.newInputStream(file)) {
            return new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> parent, String key) {
        return (List<Map<String, Object>>) parent.get(key);
    }
}
