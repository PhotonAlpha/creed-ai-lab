package com.creed.resource.security;

import com.creed.resource.security.api.DevTokenController;
import com.creed.resource.security.jwt.AccessTokenIssuer;
import com.creed.resource.security.jwt.JwtProperties;
import com.creed.resource.security.jwt.JwtVerifier;
import com.creed.resource.security.jwt.TokenType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Profile {@code ocp} wired the way the pod is: the manifests' own ConfigMap file ({@code application-ocp.yml} of
 * {@code base/} or of an environment overlay - what its {@code configMapGenerator} puts in the ConfigMap) as additional
 * location, the password as a configtree file, {@code jwt-keystore.p12} in the PKI directory - temp directories instead
 * of {@code /etc/creed/*}. Also checks the Deployment against what the profile reads, so a renamed mount or Secret key
 * fails here, not in the cluster; and each overlay's issuer against its Route host. No kustomize binary needed: the
 * overlays only replace that one file and patch the host.
 */
class OcpProfileTest {

    static final Path ROOT = Path.of("../../openshift-learning/manifests/resource-security");
    static final Path MANIFESTS = ROOT.resolve("base");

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
        useConfigOf("base");
        try (InputStream keystore = new ClassPathResource("jwt-test-keystore.p12").getInputStream()) {
            Files.copy(keystore, pki.resolve("jwt-keystore.p12"));
        }
    }

    void useConfigOf(String layer) throws Exception {
        Files.copy(ROOT.resolve(layer).resolve("application-ocp.yml"), config.resolve("application-ocp.yml"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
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

    @ParameterizedTest
    @ValueSource(strings = {"base", "overlays/sit", "overlays/uat", "overlays/prod"})
    void startsWithConfigMapAndSecretAndSignsWithTheMountedKey(String layer) throws Exception {
        useConfigOf(layer);
        Files.writeString(secrets.resolve("CREED_SECURITY_JWT_KEYSTORE_PASSWORD"), "test-only");

        try (ConfigurableApplicationContext context = start()) {
            JwtProperties properties = context.getBean(JwtProperties.class);
            // the issuer is the Route's URL: a mismatch would be signed into every token of that environment
            assertThat(properties.issuer()).isEqualTo("https://" + routeHost(layer) + "/api/security");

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

    @ParameterizedTest
    @ValueSource(strings = {"overlays/sit", "overlays/uat", "overlays/prod"})
    void overlayReplacesTheWholeFileSoItRepeatsEveryKeyOfTheBase(String layer) throws Exception {
        // behavior: replace swaps the file, nothing is merged key by key: a key the overlay forgets falls back to the
        // jar, not to the base - for the issuer that is a startup failure, for the rest a silent default
        assertThat(leafKeys("", yaml(ROOT.resolve(layer).resolve("application-ocp.yml"))))
                .containsAll(leafKeys("", yaml(MANIFESTS.resolve("application-ocp.yml"))));
        assertThat(Files.readString(ROOT.resolve(layer).resolve("kustomization.yaml")))
                .contains("name: resource-security-config", "behavior: replace", "- application-ocp.yml");
    }

    @Test
    void everyEnvironmentHasItsOwnIssuer() throws Exception {
        Set<String> hosts = new LinkedHashSet<>();
        for (String layer : List.of("base", "overlays/sit", "overlays/uat", "overlays/prod")) {
            hosts.add(routeHost(layer));
        }
        // a token's iss names the environment that signed it; two environments with one issuer accept each other's
        assertThat(hosts).hasSize(4);
    }

    /** base: route.yaml's host; an overlay: the value its route-host.yaml JSON patch writes. */
    @SuppressWarnings("unchecked")
    static String routeHost(String layer) throws Exception {
        if ("base".equals(layer)) {
            return (String) map(yaml(MANIFESTS.resolve("route.yaml")), "spec").get("host");
        }
        try (InputStream in = Files.newInputStream(ROOT.resolve(layer).resolve("route-host.yaml"))) {
            List<Map<String, Object>> ops = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            assertThat(ops).singleElement().satisfies(op -> assertThat(op.get("path")).isEqualTo("/spec/host"));
            return (String) ops.getFirst().get("value");
        }
    }

    @SuppressWarnings("unchecked")
    static Set<String> leafKeys(String prefix, Map<String, Object> node) {
        Set<String> keys = new LinkedHashSet<>();
        node.forEach((key, value) -> {
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            if (value instanceof Map<?, ?> child) {
                keys.addAll(leafKeys(path, (Map<String, Object>) child));
            } else {
                keys.add(path);
            }
        });
        return keys;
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
