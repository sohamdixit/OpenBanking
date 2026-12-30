package com.openbanking.common;

import java.time.Instant;

/**
 * The event contract shared by producer (ingestion-service) and consumer
 * (categorization-service). Framework-free on purpose.
 */
public record TransactionEvent(
        String eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        String customerId,
        String accountId,
        String dedupKey,
        TransactionPayload payload
) {
    public static final String INGESTED = "TransactionIngested";
    public static final String SETTLED = "TransactionSettled";
    public static final String DROPPED = "TransactionDropped";
}
