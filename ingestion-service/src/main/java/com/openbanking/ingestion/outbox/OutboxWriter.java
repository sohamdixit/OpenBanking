package com.openbanking.ingestion.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openbanking.common.TransactionEvent;
import com.openbanking.common.TransactionPayload;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/** Queues events for OutboxPoller. Call it inside the transaction that produced the event. */
@Component
public class OutboxWriter {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public OutboxWriter(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void ingested(UUID customerId, UUID accountId, String dedupKey, TransactionPayload payload) {
        TransactionEvent event = new TransactionEvent(
                UUID.randomUUID().toString(), TransactionEvent.INGESTED, 2, Instant.now(),
                customerId.toString(), accountId.toString(), dedupKey, payload);
        try {
            jdbc.update("INSERT INTO write_model.outbox (aggregate_id, event_type, payload) " +
                            "VALUES (?, ?, ?::jsonb)",
                    accountId, event.eventType(), mapper.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialise event for " + dedupKey, e);
        }
    }
}
