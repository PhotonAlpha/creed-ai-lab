package com.creed.resource.jdbc;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Audit events over HTTP → templates → H2: insert, read the unsent ones, mark them sent - each repeatable. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuditEventApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    DataSource dataSource;

    @Test
    void anEventIsStoredOnceAndPendingUntilMarkedSent() throws Exception {
        send("/audit-events", "{\"events\":[" + event("e-1") + "," + event("e-2") + "]}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.inserted").value(2));
        send("/audit-events", "{\"events\":[" + event("e-2") + "," + event("e-3") + "]}")
                .andExpect(jsonPath("$.inserted").value(1));

        mvc.perform(get("/audit-events/pending").param("limit", "2"))
                .andExpect(jsonPath("$[*].eventId", contains("e-1", "e-2")))
                .andExpect(jsonPath("$[0].occurredAt").value("2026-12-24T08:00:00Z"))
                .andExpect(jsonPath("$[0].headers.Accept", contains("a", "b's")));

        send("/audit-events/sent", "{\"eventIds\":[\"e-1\",\"e-2\"]}").andExpect(jsonPath("$.marked").value(2));
        send("/audit-events/sent", "{\"eventIds\":[\"e-1\"]}").andExpect(jsonPath("$.marked").value(0));
        mvc.perform(get("/audit-events/pending")).andExpect(jsonPath("$[*].eventId", contains("e-3")));
    }

    @Test
    void anIncompleteEventIsRefused() throws Exception {
        send("/audit-events", "{\"events\":[{\"eventId\":\"x\"}]}").andExpect(status().isBadRequest());
        send("/audit-events", "{\"events\":[]}").andExpect(status().isBadRequest());
    }

    /** The write pool must not replace Boot's: the queries' pool is still the read-only one. */
    @Test
    void theDefaultPoolIsStillReadOnly() {
        assertThat(((HikariDataSource) dataSource).getPoolName()).isEqualTo("creed-jdbc-pool");
        assertThat(((HikariDataSource) dataSource).isReadOnly()).isTrue();
    }

    private ResultActions send(String path, String body) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String event(String id) {
        return """
                {"eventId":"%s","occurredAt":"2026-12-24T16:00:00+08:00","service":"creed-simple-metrics","instance":"pod-1",
                 "method":"GET","path":"/simple/api/hello","clientIp":"10.0.0.1","status":200,"durationMs":12,
                 "headers":{"Accept":["a","b's"]}}""".formatted(id);
    }
}
