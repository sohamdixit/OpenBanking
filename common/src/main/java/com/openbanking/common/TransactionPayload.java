package com.openbanking.common;

import java.time.Instant;

public record TransactionPayload(
        long amountMinor,
        String currency,
        Instant bookedAt,
        String description,
        String merchantName,
        String providerCategory,
        String status,
        String supersedesDedupKey
) {
}
