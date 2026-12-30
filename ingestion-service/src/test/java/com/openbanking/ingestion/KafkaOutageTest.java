package com.openbanking.ingestion;

import com.openbanking.common.TransactionPayload;
import com.openbanking.ingestion.outbox.OutboxWriter;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Events saved while Kafka is down are delivered once it comes back. */
@SpringBootTest(properties = {
        "app.seed.enabled=false",
        // Give up on a send quickly, so the outage makes sends fail instead of just waiting.
        "spring.kafka.producer.properties.max.block.ms=1000",
        "spring.kafka.producer.properties.request.timeout.ms=500",
        "spring.kafka.producer.properties.delivery.timeout.ms=1000"
})
@Testcontainers
class KafkaOutageTest {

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

    @Autowired OutboxWriter outbox;
    @Autowired JdbcTemplate jdbc;

    @Test
    void eventsAreDeliveredAfterKafkaComesBack() {
        add("before");
        await().atMost(Duration.ofSeconds(30)).until(() -> unpublished() == 0);

        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            add("during-1");
            add("during-2");
            // Long enough for several sends to fail. The events must stay in the outbox.
            await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(8)).until(() -> unpublished() == 2);
        } finally {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        await().atMost(Duration.ofSeconds(30)).until(() -> unpublished() == 0);
        // Events may arrive twice, so compare the distinct ones.
        assertThat(deliveredKeys()).containsExactlyInAnyOrder("before", "during-1", "during-2");
    }

    private void add(String dedupKey) {
        outbox.ingested(UUID.randomUUID(), UUID.randomUUID(), dedupKey,
                new TransactionPayload(-100, "GBP", Instant.now(), "TESCO", "Tesco", null, "SETTLED", null));
    }

    private int unpublished() {
        return jdbc.queryForObject(
                "SELECT count(*) FROM write_model.outbox WHERE published_at IS NULL", Integer.class);
    }

    private Set<String> deliveredKeys() {
        Set<String> keys = new HashSet<>();
        try (var consumer = new KafkaConsumer<String, String>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"),
                new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of("transactions"));
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                consumer.poll(Duration.ofMillis(200)).forEach(
                        r -> keys.add(r.value().replaceAll(".*\"dedupKey\": ?\"([^\"]+)\".*", "$1")));
                return keys.size() >= 3;
            });
        }
        return keys;
    }
}
