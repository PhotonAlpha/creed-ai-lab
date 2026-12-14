package com.creed.resource.jdbc;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole path - request → template → JdbcClient → H2 (PostgreSQL mode, Flyway V1 + V2 seed) → JSON. Seed: 10
 * customers, 40 orders, 10 per status, ids in insert order. Paths without the context path: MockMvc does not apply it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrderApiTest {

    @Autowired
    MockMvc mvc;

    @Test
    void firstPageByDefault() throws Exception {
        mvc.perform(get("/orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(40))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.items", hasSize(20)))
                .andExpect(jsonPath("$.items[0].id").value(1))
                .andExpect(jsonPath("$.items[0].customerName").value("Alice Chen"))
                .andExpect(jsonPath("$.items[0].createdAt", matchesPattern("2026-11-01T08:00:00Z")));
    }

    @Test
    void filtersCombine() throws Exception {
        mvc.perform(get("/orders").param("status", "PAID").param("from", "2026-12-01T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[*].status", everyItem(is("PAID"))))
                .andExpect(jsonPath("$.items[*].createdAt", everyItem(matchesPattern("2026-12-.*"))));
    }

    @Test
    void idsExpandIntoTheInList() throws Exception {
        mvc.perform(get("/orders").param("ids", "3,1,2").param("sort", "id"))
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].id", contains(1, 2, 3)));
    }

    @Test
    void sortAndPage() throws Exception {
        mvc.perform(get("/orders").param("sort", "id").param("direction", "desc").param("page", "1").param("size", "5"))
                .andExpect(jsonPath("$.items[*].id", contains(35, 34, 33, 32, 31)));
    }

    @Test
    void wildcardsInTheSearchTextMatchLiterally() throws Exception {
        // customer 9 is "100% Natural Ltd": a raw "%" would match every name
        mvc.perform(get("/orders").param("customer", "100%"))
                .andExpect(jsonPath("$.total").value(4))
                .andExpect(jsonPath("$.items[*].customerName", everyItem(is("100% Natural Ltd"))));
        // "_" would match any one character, e.g. "snake case"; customer 10 is "snake_case Co"
        mvc.perform(get("/orders").param("customer", "SNAKE_"))
                .andExpect(jsonPath("$.items[*].customerName", everyItem(is("snake_case Co"))));
    }

    @Test
    void injectionTextIsJustAValue() throws Exception {
        mvc.perform(get("/orders").param("customer", "' OR 1=1 --"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void badParametersAre400BeforeAnySql() throws Exception {
        mvc.perform(get("/orders").param("sort", "o.id; DROP TABLE orders"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid query parameters: sort"))
                .andExpect(jsonPath("$.errors.sort").value("must match \"id|created|amount\""));
        mvc.perform(get("/orders").param("status", "LOST"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/orders").param("size", "1000"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/reports/order-stats").param("groupBy", "c.email"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void oneOrder() throws Exception {
        mvc.perform(get("/orders/9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerName").value("100% Natural Ltd"))
                .andExpect(jsonPath("$.customerTier").value("GOLD"));
        mvc.perform(get("/orders/999"))
                .andExpect(status().isNotFound());
    }

    @Test
    void statsPerStatusAndPerTier() throws Exception {
        mvc.perform(get("/reports/order-stats"))
                .andExpect(jsonPath("$[*].groupKey", contains("CANCELLED", "NEW", "PAID", "SHIPPED")))
                .andExpect(jsonPath("$[*].orderCount", everyItem(is(10))));
        mvc.perform(get("/reports/order-stats").param("groupBy", "TIER").param("excludeCancelled", "true"))
                .andExpect(jsonPath("$[*].groupKey", contains("GOLD", "PLATINUM", "STANDARD")));
    }
}
