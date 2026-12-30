package com.openbanking.categorization;

import com.openbanking.common.TransactionEvent;
import com.openbanking.common.TransactionPayload;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure function from event to projection row. The categorisation cascade:
 * manual override > merchant rule > provider category > UNCATEGORIZED.
 * Every write is an idempotent upsert keyed on dedup_key, which makes
 * at-least-once delivery and replay safe.
 */
@Service
public class CategorizationService {

    private final JdbcTemplate jdbc;

    public CategorizationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Decision(String category, String source) {}

    @Transactional
    public void apply(TransactionEvent event) {
        if (TransactionEvent.DROPPED.equals(event.eventType())) {
            jdbc.update("DELETE FROM read_model.categorized_transaction WHERE dedup_key = ?",
                    event.dedupKey());
            return;
        }

        TransactionPayload p = event.payload();
        Decision decision = decide(event.dedupKey(), p);

        jdbc.update("INSERT INTO read_model.categorized_transaction " +
                        "(id, account_id, dedup_key, amount_minor, currency, booked_at, description, " +
                        " merchant_name, status, category, category_source, projected_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now()) " +
                        "ON CONFLICT (dedup_key) DO UPDATE SET " +
                        " amount_minor = EXCLUDED.amount_minor, currency = EXCLUDED.currency, " +
                        " booked_at = EXCLUDED.booked_at, description = EXCLUDED.description, " +
                        " merchant_name = EXCLUDED.merchant_name, status = EXCLUDED.status, " +
                        " category = EXCLUDED.category, category_source = EXCLUDED.category_source, " +
                        " projected_at = now()",
                UUID.randomUUID(), UUID.fromString(event.accountId()), event.dedupKey(),
                p.amountMinor(), p.currency(),
                OffsetDateTime.ofInstant(p.bookedAt(), ZoneOffset.UTC),
                p.description(), p.merchantName(), p.status(),
                decision.category(), decision.source());

        if (TransactionEvent.SETTLED.equals(event.eventType()) && p.supersedesDedupKey() != null) {
            jdbc.update("DELETE FROM read_model.categorized_transaction WHERE dedup_key = ?",
                    p.supersedesDedupKey());
        }
    }

    private Decision decide(String dedupKey, TransactionPayload p) {
        // 1. Manual override always wins.
        List<String> override = jdbc.queryForList(
                "SELECT category FROM read_model.category_override WHERE dedup_key = ?",
                String.class, dedupKey);
        if (!override.isEmpty()) {
            return new Decision(override.get(0), "MANUAL");
        }

        // 2. Merchant rules, lowest priority number wins.
        String haystackMerchant = p.merchantName() == null ? "" : p.merchantName().toUpperCase();
        String haystackDesc = p.description() == null ? "" : p.description().toUpperCase();
        List<Map<String, Object>> rules = jdbc.queryForList(
                "SELECT pattern, match_type, category FROM read_model.merchant_rule ORDER BY priority ASC, id ASC");
        for (Map<String, Object> rule : rules) {
            String pattern = String.valueOf(rule.get("pattern")).toUpperCase();
            String type = String.valueOf(rule.get("match_type"));
            if (matches(pattern, type, haystackMerchant) || matches(pattern, type, haystackDesc)) {
                return new Decision(String.valueOf(rule.get("category")), "RULE");
            }
        }

        // 3. Provider category fallback.
        if (p.providerCategory() != null && !p.providerCategory().isBlank()) {
            return new Decision(p.providerCategory(), "PROVIDER");
        }

        // 4. Honest fallback.
        return new Decision("UNCATEGORIZED", "UNCATEGORIZED");
    }

    private boolean matches(String pattern, String type, String value) {
        if (value == null || value.isEmpty()) return false;
        return switch (type) {
            case "EXACT" -> value.equals(pattern);
            case "REGEX" -> Pattern.compile(pattern).matcher(value).find();
            default -> value.contains(pattern); // CONTAINS
        };
    }
}
