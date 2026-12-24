package com.creed.simple.audit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuditEventProperties.class)
public class AuditEventConfiguration {

    @Bean
    AuditEventClient auditEventClient(AuditEventProperties properties) {
        return new AuditEventClient(properties);
    }

    /** Always there: the route refers to it even while it is switched off. */
    @Bean
    AuditEventSync auditEventSync(AuditEventClient client, AuditEventProperties properties) {
        return new AuditEventSync(client, properties.sync());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty("creed.audit-event.capture.enabled")
    AuditEventRecorder auditEventRecorder(AuditEventClient client, AuditEventProperties properties) {
        return new AuditEventRecorder(client, properties.capture());
    }

    @Bean
    @ConditionalOnProperty("creed.audit-event.capture.enabled")
    AuditEventRoutePolicyFactory auditEventRoutePolicyFactory(AuditEventRecorder recorder,
            AuditEventProperties properties, @Value("${spring.application.name}") String service,
            @Value("${HOSTNAME:local}") String instance) {
        return new AuditEventRoutePolicyFactory(recorder, properties.capture().maskedHeaders(), service, instance);
    }
}
