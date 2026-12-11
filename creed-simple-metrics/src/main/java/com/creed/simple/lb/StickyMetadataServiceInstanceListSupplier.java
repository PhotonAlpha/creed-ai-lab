package com.creed.simple.lb;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.Request;
import org.springframework.cloud.client.loadbalancer.RequestData;
import org.springframework.cloud.client.loadbalancer.RequestDataContext;
import org.springframework.cloud.kubernetes.commons.discovery.KubernetesServiceInstance;
import org.springframework.cloud.loadbalancer.core.DelegatingServiceInstanceListSupplier;
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * Sticky-session selection layer on top of the health-checked alive list: when the request being routed
 * carries a {@code stickyId} cookie, the alive instances are narrowed to those whose registry
 * {@code metadata.stickyId} equals it — so the caller keeps landing on "its" instance.
 *
 * <p>The id is read off the {@link RequestDataContext} of the current selection, exactly like Spring's
 * own {@code RequestBasedStickySessionServiceInstanceListSupplier} — i.e. from the <em>outgoing</em>
 * request's cookies. Both downstream paths supply that context: the {@code @LoadBalanced} RestClient
 * gets it from {@code BlockingLoadBalancerClient.execute(...)}, and the camel-http path from
 * {@link LoadBalancerRoutePlanner}'s three-arg {@code determineRoute}. Nothing here is thread-bound, so
 * Camel's multicast/aggregation pools and the async {@code ProducerTemplate} need no context
 * propagation for stickiness to hold.
 *
 * <p>Selection contract:
 * <ul>
 *   <li>no sticky cookie (or no request context at all) → the full alive list (plain round-robin);</li>
 *   <li>sticky id matches ≥1 alive instance → only the matching instance(s);</li>
 *   <li>sticky id matches nothing alive (unknown id, or the pinned instance failed its health check)
 *       → <em>fall back</em> to the full alive list with a WARN, availability over stickiness.</li>
 * </ul>
 *
 * <p><b>Where the instance's sticky value comes from</b> ({@code creed.lb.sticky.metadata-key}, default {@code stickyId}):
 * the instance's {@code getMetadata()} first - the static {@code SimpleDiscoveryClient} list in application.yml - then,
 * for an OpenShift / Kubernetes instance ({@link KubernetesServiceInstance}, profile {@code ocp}), the pod's labels and
 * then its annotations. spring-cloud-kubernetes 5.0.3 keeps those apart, in {@code podMetadata()}, and copies only the
 * {@code zone} label into {@code getMetadata()} - so a pod-level key is invisible without this fallback. A Deployment
 * cannot give its pods different values; on OCP the key is {@code statefulset.kubernetes.io/pod-name}, the label every
 * StatefulSet pod carries (docs/ocp-deployment.md), and the caller pins with the pod name.
 */
@Slf4j
public class StickyMetadataServiceInstanceListSupplier extends DelegatingServiceInstanceListSupplier {

    /** Registry metadata key carrying an instance's sticky id (see application.yml simple instances). */
    public static final String STICKY_METADATA_KEY = "stickyId";

    /** Cookie the caller pins with; same name as the metadata key. */
    public static final String STICKY_COOKIE = "stickyId";

    private final String metadataKey;

    public StickyMetadataServiceInstanceListSupplier(ServiceInstanceListSupplier delegate) {
        this(delegate, STICKY_METADATA_KEY);
    }

    /** @param metadataKey the metadata / pod label / pod annotation holding an instance's sticky value */
    public StickyMetadataServiceInstanceListSupplier(ServiceInstanceListSupplier delegate, String metadataKey) {
        super(delegate);
        this.metadataKey = StringUtils.hasText(metadataKey) ? metadataKey : STICKY_METADATA_KEY;
    }

    /** No request in scope (eager cache warm-up, direct supplier calls) — nothing to pin on. */
    @Override
    public Flux<List<ServiceInstance>> get() {
        return this.delegate.get();
    }

    @Override
    public Flux<List<ServiceInstance>> get(Request request) {
        String stickyId = stickyIdOf(request);
        return this.delegate.get(request).map(alive -> select(alive, stickyId, metadataKey));
    }

    /** The {@code stickyId} cookie of the request being routed, or {@code null} when it carries none. */
    static String stickyIdOf(Request<?> request) {
        if (request == null || !(request.getContext() instanceof RequestDataContext context)) {
            return null;
        }
        RequestData clientRequest = context.getClientRequest();
        if (clientRequest == null) {
            return null;
        }
        MultiValueMap<String, String> cookies = clientRequest.getCookies();
        return cookies == null ? null : cookies.getFirst(STICKY_COOKIE);
    }

    static List<ServiceInstance> select(List<ServiceInstance> alive, String stickyId) {
        return select(alive, stickyId, STICKY_METADATA_KEY);
    }

    static List<ServiceInstance> select(List<ServiceInstance> alive, String stickyId, String metadataKey) {
        if (!StringUtils.hasText(stickyId)) {
            return alive;
        }
        List<ServiceInstance> matched = alive.stream()
                .filter(instance -> stickyId.equals(stickyValue(instance, metadataKey)))
                .toList();
        if (matched.isEmpty()) {
            log.warn("[LB-STICKY] no alive instance with metadata.{}={} — falling back to all {} alive instance(s)",
                    metadataKey, stickyId, alive.size());
            return alive;
        }
        if (log.isDebugEnabled()) {
            log.debug("[LB-STICKY] {}={} pinned to {}", metadataKey, stickyId,
                    matched.stream().map(i -> i.getHost() + ":" + i.getPort()).toList());
        }
        return matched;
    }

    /** The instance's value for {@code key}: its metadata, else (Kubernetes) its pod's labels, else annotations. */
    static String stickyValue(ServiceInstance instance, String key) {
        Map<String, String> metadata = instance.getMetadata();
        String value = metadata == null ? null : metadata.get(key);
        if (value != null || !(instance instanceof KubernetesServiceInstance k8s)) {
            return value;
        }
        Map<String, Map<String, String>> pod = k8s.podMetadata();
        if (pod == null) {
            return null;
        }
        for (String part : List.of("labels", "annotations")) {
            Map<String, String> values = pod.get(part);
            if (values != null && values.get(key) != null) {
                return values.get(key);
            }
        }
        return null;
    }
}
