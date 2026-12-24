package com.creed.simple.web;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CamelPathsTest {

    @Test
    void followsTheServletMapping() {
        assertThat(CamelPaths.apiPattern("/*")).isEqualTo("/api/*");
        assertThat(CamelPaths.apiPattern("/camel/*")).isEqualTo("/camel/api/*");
        assertThat(CamelPaths.apiPrefix("/*")).isEqualTo("/api/");
    }
}
