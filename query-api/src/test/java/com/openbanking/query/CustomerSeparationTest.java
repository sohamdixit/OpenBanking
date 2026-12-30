package com.openbanking.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A customer can only read and change their own data. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CustomerSeparationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../infra/postgres/init.sql"),
                    "/docker-entrypoint-initdb.d/init.sql");

    @DynamicPropertySource
    static void connect(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private static final UUID ALEX = UUID.fromString("a1e00000-0000-0000-0000-000000000001");
    private static final UUID SAM = UUID.fromString("5a300000-0000-0000-0000-000000000002");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    private UUID alexTransaction;
    private UUID samTransaction;

    @BeforeEach
    void bothCustomersHaveOneTransaction() {
        jdbc.update("TRUNCATE read_model.categorized_transaction, read_model.category_override, " +
                "read_model.account_summary");
        // Both use the same dedup_key, which must be allowed on different accounts.
        alexTransaction = addTransaction(ALEX, "Alex's account", "TESCO", -1000);
        samTransaction = addTransaction(SAM, "Sam's account", "ASDA", -2500);
    }

    @Test
    void everyReadReturnsOnlyTheCustomersOwnData() throws Exception {
        String alex = logIn("alex");

        mvc.perform(as(alex, get("/api/accounts")))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].displayName").value("Alex's account"));
        mvc.perform(as(alex, get("/api/transactions")))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].description").value("TESCO"));
        mvc.perform(as(alex, get("/api/analytics/spend-by-category")))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].totalMinor").value(1000));
        String overTime = mvc.perform(as(alex, get("/api/analytics/spend-over-time")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long total = 0;
        for (var day : mapper.readTree(overTime)) total += day.get("totalMinor").asLong();
        assertThat(total).isEqualTo(1000);
    }

    @Test
    void changingAnotherCustomersTransactionIsNotFoundAndChangesNothing() throws Exception {
        String alex = logIn("alex");

        mvc.perform(as(alex, recategorize(samTransaction))).andExpect(status().isNotFound());
        assertThat(categoryOf(samTransaction)).isEqualTo("Groceries");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM read_model.category_override", Integer.class)).isZero();

        mvc.perform(as(alex, recategorize(alexTransaction))).andExpect(status().isOk());
        assertThat(categoryOf(alexTransaction)).isEqualTo("Shopping");
    }

    @Test
    void nothingIsReadableWithoutAValidLogin() throws Exception {
        for (String path : new String[]{"/api/accounts", "/api/transactions", "/api/categories",
                "/api/analytics/spend-by-category", "/api/analytics/spend-over-time"}) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
        String token = logIn("alex");
        String forged = token.substring(0, token.lastIndexOf('.') + 1) + "x".repeat(43);
        mvc.perform(as(forged, get("/api/accounts"))).andExpect(status().isUnauthorized());
        mvc.perform(login("someone-else")).andExpect(status().isUnauthorized());
    }

    private UUID addTransaction(UUID customer, String accountName, String description, long amountMinor) {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO read_model.account_summary " +
                        "(account_id, customer_id, display_name, currency, connection_status, cadence_tier) " +
                        "VALUES (?, ?, ?, 'GBP', 'ACTIVE', 'ACTIVE')",
                account, customer, accountName);
        jdbc.update("INSERT INTO read_model.categorized_transaction " +
                        "(id, customer_id, account_id, dedup_key, amount_minor, currency, booked_at, description, " +
                        " status, category, category_source) " +
                        "VALUES (?, ?, ?, 'ptx:1', ?, 'GBP', now(), ?, 'SETTLED', 'Groceries', 'RULE')",
                id, customer, account, amountMinor, description);
        return id;
    }

    private String categoryOf(UUID id) {
        return jdbc.queryForObject(
                "SELECT category FROM read_model.categorized_transaction WHERE id = ?", String.class, id);
    }

    private String logIn(String customer) throws Exception {
        String body = mvc.perform(login(customer)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body).get("token").asText();
    }

    private static MockHttpServletRequestBuilder login(String customer) {
        return post("/demo/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"customer\": \"" + customer + "\"}");
    }

    private static MockHttpServletRequestBuilder recategorize(UUID id) {
        return patch("/api/transactions/{id}/category", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"category\": \"Shopping\"}");
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer " + token);
    }
}
