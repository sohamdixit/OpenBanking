package com.openbanking.ingestion.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openbanking.common.TransactionEvent;
import com.openbanking.common.TransactionPayload;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Re-publishes history from raw_transaction, in original order, with no TrueLayer
 * calls. Rebuilds the read model from data we already hold.
 */
@RestController
public class AdminReplayController {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AdminReplayController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @PostMapping("/admin/replay")
    public Map<String, Object> replay(@RequestBody Map<String, String> body) throws Exception {
        String accountId = body.get("accountId");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT account_id, dedup_key, amount_minor, currency, booked_at, description, " +
                        "       merchant_name, provider_category, status " +
                        "FROM write_model.raw_transaction WHERE account_id = ? ORDER BY first_seen_at",
                UUID.fromString(accountId));

        int published = 0;
        for (Map<String, Object> r : rows) {
            TransactionEvent event = new TransactionEvent(
                    UUID.randomUUID().toString(),
                    TransactionEvent.INGESTED,
                    1,
                    Instant.now(),
                    String.valueOf(r.get("account_id")),
                    String.valueOf(r.get("dedup_key")),
                    new TransactionPayload(
                            ((Number) r.get("amount_minor")).longValue(),
                            String.valueOf(r.get("currency")).trim(),
                            ((java.sql.Timestamp) r.get("booked_at")).toInstant(),
                            String.valueOf(r.get("description")),
                            (String) r.get("merchant_name"),
                            (String) r.get("provider_category"),
                            String.valueOf(r.get("status")),
                            null));
            String json = mapper.writeValueAsString(event);
            jdbc.update("INSERT INTO write_model.outbox (aggregate_id, event_type, payload) VALUES (?, ?, ?::jsonb)",
                    UUID.fromString(accountId), TransactionEvent.INGESTED, json);
            published++;
        }
        return Map.of("republished", published);
    }
}
