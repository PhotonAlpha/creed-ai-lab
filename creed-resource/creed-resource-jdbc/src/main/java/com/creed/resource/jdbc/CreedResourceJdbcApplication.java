package com.creed.resource.jdbc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CreedResourceJdbcApplication {

    public static void main(String[] args) {
        SpringApplication.run(CreedResourceJdbcApplication.class, args);
    }
}
