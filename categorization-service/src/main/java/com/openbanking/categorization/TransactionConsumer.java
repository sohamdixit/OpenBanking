package com.openbanking.categorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openbanking.common.TransactionEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class TransactionConsumer {

    private static final Logger log = LoggerFactory.getLogger(TransactionConsumer.class);

    private final ObjectMapper mapper;
    private final CategorizationService service;

    public TransactionConsumer(ObjectMapper mapper, CategorizationService service) {
        this.mapper = mapper;
        this.service = service;
    }

    @KafkaListener(topics = "${app.topic}", groupId = "categorization")
    public void onMessage(String value) {
        try {
            TransactionEvent event = mapper.readValue(value, TransactionEvent.class);
            service.apply(event);
        } catch (Exception e) {
            log.error("Failed to process event: {}", e.getMessage(), e);
            throw new RuntimeException(e); // let the container retry rather than silently drop
        }
    }
}
