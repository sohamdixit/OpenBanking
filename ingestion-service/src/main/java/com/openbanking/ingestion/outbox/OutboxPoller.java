package com.openbanking.ingestion.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * Reads unpublished outbox rows in id order and publishes them to Kafka, then
 * marks them published. At-least-once: a crash after send but before the update
 * simply republishes next tick. Consumers are idempotent. The transaction holds
 * the SKIP LOCKED row locks until the rows are marked published.
 */
@Component
public class OutboxPoller {

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    public OutboxPoller(JdbcTemplate jdbc,
                        KafkaTemplate<String, String> kafka,
                        @Value("${app.topic}") String topic) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.topic = topic;
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    public void drain() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, aggregate_id, payload::text AS payload FROM write_model.outbox " +
                        "WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED");
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String key = String.valueOf(row.get("aggregate_id"));
            String payload = String.valueOf(row.get("payload"));
            try {
                kafka.send(topic, key, payload).get();
                jdbc.update("UPDATE write_model.outbox SET published_at = now() WHERE id = ?", id);
            } catch (Exception e) {
                log.warn("Failed to publish outbox row {}: {}", id, e.getMessage());
                break; // preserve order; retry next tick
            }
        }
    }
}
