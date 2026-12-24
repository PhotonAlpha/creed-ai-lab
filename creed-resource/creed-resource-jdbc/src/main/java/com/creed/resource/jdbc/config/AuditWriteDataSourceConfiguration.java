package com.creed.resource.jdbc.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * A small writable pool for the audit events, so that {@code spring.datasource} can stay read-only for every query.
 * {@code defaultCandidate = false}: Boot's own DataSource, JdbcClient and transaction manager do not back off for it, and
 * nothing gets it without asking by name.
 */
@Configuration(proxyBeanMethods = false)
public class AuditWriteDataSourceConfiguration {

    @Bean(defaultCandidate = false)
    HikariDataSource auditWriteDataSource(DataSourceProperties properties,
                                          @Value("${creed.jdbc.audit.db-user:}") String user,
                                          @Value("${creed.jdbc.audit.db-password:}") String password,
                                          @Value("${creed.jdbc.audit.maximum-pool-size:3}") int maximumPoolSize) {
        var builder = properties.initializeDataSourceBuilder().type(HikariDataSource.class);
        if (!user.isBlank()) {
            builder.username(user).password(password);
        }
        HikariDataSource pool = builder.build();
        pool.setPoolName("creed-jdbc-audit-write-pool");
        pool.setMaximumPoolSize(maximumPoolSize);
        pool.setConnectionTimeout(5000);
        return pool;
    }
}
