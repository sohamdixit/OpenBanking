package com.openbanking.categorization;

import com.openbanking.ingestion.outbox.OutboxPoller;
import com.openbanking.ingestion.outbox.OutboxWriter;
import com.openbanking.ingestion.seed.SeedRunner;
import com.openbanking.ingestion.web.AdminReplayController;
import com.openbanking.ingestion.web.AdminReplayController.ReplayRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Replaying from raw_transaction rebuilds the same read model and keeps manual corrections.
 * Uses the real path: raw_transaction, outbox, Kafka, categorisation, read model.
 */
@SpringBootTest(properties = "app.seed.enabled=true")
@Import({SeedRunner.class, OutboxWriter.class, OutboxPoller.class, AdminReplayController.class})
@Testcontainers
class ReplayTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withCopyFileToContainer(
                    MountableFile.forHostPath("../infra/postgres/init.sql"),
                    "/docker-entrypoint-initdb.d/init.sql");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.0");

    @DynamicPropertySource
    static void connect(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OutboxPoller poller;
    @Autowired AdminReplayController replay;

    @Test
    void replayRebuildsTheSameRowsAndKeepsCorrections() {
        int expected = count("write_model.raw_transaction");
        assertThat(expected).isPositive();
        waitForRows(expected);
        UUID corrected = correctOneTransaction();
        List<Map<String, Object>> before = readModel();

        jdbc.update("DELETE FROM read_model.categorized_transaction");
        for (UUID account : jdbc.queryForList("SELECT id FROM write_model.account", UUID.class)) {
            replay.replay(new ReplayRequest(account, null, null));
        }
        waitForRows(expected);

        assertThat(readModel()).isEqualTo(before);
        assertThat(before).filteredOn(row -> "MANUAL".equals(row.get("category_source")))
                .singleElement()
                .satisfies(row -> assertThat(row.get("account_id")).isEqualTo(corrected));
    }

    /** Saves the same two changes as query-api, and returns the account they belong to. */
    private UUID correctOneTransaction() {
        UUID account = jdbc.queryForObject(
                "SELECT account_id FROM read_model.categorized_transaction WHERE dedup_key = 'ptx:seed-1' LIMIT 1",
                UUID.class);
        jdbc.update("UPDATE read_model.categorized_transaction SET category = 'Gifts', category_source = 'MANUAL' " +
                "WHERE account_id = ? AND dedup_key = 'ptx:seed-1'", account);
        jdbc.update("INSERT INTO read_model.category_override (account_id, dedup_key, category) " +
                "VALUES (?, 'ptx:seed-1', 'Gifts')", account);
        return account;
    }

    private void waitForRows(int expected) {
        await().atMost(Duration.ofSeconds(60)).until(() -> {
            poller.drain();
            return count("read_model.categorized_transaction") == expected;
        });
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /** Everything except the generated id and the time the row was written. */
    private List<Map<String, Object>> readModel() {
        return jdbc.queryForList(
                "SELECT customer_id, account_id, dedup_key, amount_minor, currency, booked_at, description, " +
                        "       merchant_name, status, category, category_source " +
                        "FROM read_model.categorized_transaction ORDER BY account_id, dedup_key");
    }
}
