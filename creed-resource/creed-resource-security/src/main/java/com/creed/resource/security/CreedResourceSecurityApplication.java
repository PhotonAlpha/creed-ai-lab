package com.creed.resource.security;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

/**
 * JWT only, no user store: {@link UserDetailsServiceAutoConfiguration} would otherwise create an in-memory user with a
 * generated password (and log it). Excluded here, not with {@code spring.autoconfigure.exclude}: creed-common-metrics'
 * {@code application-actuator.yml} sets that list, and a profile file replaces a list - this module's entry would be
 * silently dropped.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class CreedResourceSecurityApplication {

    public static void main(String[] args) {
        SpringApplication.run(CreedResourceSecurityApplication.class, args);
    }
}
