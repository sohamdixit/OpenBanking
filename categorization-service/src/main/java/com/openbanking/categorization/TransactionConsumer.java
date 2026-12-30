package com.openbanking.categorization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openbanking.common.TransactionEvent;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Exceptions propagate to Spring Kafka's default error handler, which retries a
 * few times, then logs the event and moves on. A replay recovers skipped events.
 */
@Component
public class TransactionConsumer {

    private final ObjectMapper mapper;
    private final CategorizationService service;

    public TransactionConsumer(ObjectMapper mapper, CategorizationService service) {
        this.mapper = mapper;
        this.service = service;
    }

    @KafkaListener(topics = "${app.topic}")
    public void onMessage(String value) throws JsonProcessingException {
        service.apply(mapper.readValue(value, TransactionEvent.class));
    }
}
