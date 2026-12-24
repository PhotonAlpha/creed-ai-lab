package com.creed.simple.config;

import org.apache.camel.cluster.CamelClusterService;
import org.apache.camel.component.file.cluster.FileLockClusterService;
import org.apache.camel.component.kubernetes.cluster.KubernetesClusterService;
import org.apache.camel.component.kubernetes.cluster.LeaseResourceType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Who runs the {@code master:<name>:quartz:...} routes (camel/scheduled-routes.xml): one instance holds the lock of that
 * name, the others wait for it. {@code creed.leader-election.mode}: {@code kubernetes} = a Lease in the pod's namespace,
 * {@code file} = a locked file, for instances on one machine (development). Neither needs a database.
 *
 * <p>Around a change of leader two instances can briefly both be running a job: jobs must stand being repeated.
 */
@Configuration(proxyBeanMethods = false)
public class LeaderElectionConfiguration {

    /**
     * Needs a ServiceAccount that may get / create / update leases and list pods
     * (openshift-learning/manifests/simple-metrics/leader-election-rbac.yaml).
     *
     * @param appLabel the pods' {@code app} label: candidates are the pods that carry it
     */
    @Bean
    @ConditionalOnProperty(name = "creed.leader-election.mode", havingValue = "kubernetes")
    CamelClusterService kubernetesClusterService(@Value("${HOSTNAME}") String podName,
                                                 @Value("${creed.leader-election.app-label}") String appLabel) {
        KubernetesClusterService service = new KubernetesClusterService();
        service.setPodName(podName);
        service.setLeaseResourceType(LeaseResourceType.Lease);
        service.setKubernetesResourceName(appLabel);
        service.setClusterLabels(Map.of("app", appLabel));
        return service;
    }

    @Bean
    @ConditionalOnProperty(name = "creed.leader-election.mode", havingValue = "file", matchIfMissing = true)
    CamelClusterService fileClusterService(@Value("${KUBERNETES_SERVICE_HOST:}") String kubernetes,
            @Value("${creed.leader-election.file-root:${java.io.tmpdir}/creed-simple-metrics-leader}") Path root) {
        if (!kubernetes.isBlank()) {
            // each pod has a file system of its own: every pod would be the leader
            throw new IllegalStateException("creed.leader-election.mode=file in a Kubernetes pod; set it to kubernetes");
        }
        FileLockClusterService service = new FileLockClusterService();
        service.setRoot(root.toString());
        service.setAcquireLockDelay(1, TimeUnit.SECONDS);
        service.setAcquireLockInterval(5, TimeUnit.SECONDS);
        return service;
    }
}
