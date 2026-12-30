package com.openbanking.query.web;

import com.openbanking.query.auth.CustomerId;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class TransactionController {

    private final JdbcTemplate jdbc;

    public TransactionController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/transactions")
    public Map<String, Object> list(
            @CustomerId UUID customerId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<String> category,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {

        StringBuilder sql = new StringBuilder(
                "SELECT id, booked_at, description, merchant_name, amount_minor, currency, " +
                        "       status, category, category_source " +
                        "FROM read_model.categorized_transaction WHERE customer_id = ?");
        List<Object> args = new ArrayList<>(List.of(customerId));

        if (from != null) {
            sql.append(" AND booked_at >= ?");
            args.add(from.atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (to != null) {
            sql.append(" AND booked_at < ?");
            args.add(to.atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (category != null && !category.isEmpty()) {
            sql.append(" AND category IN (")
               .append(String.join(",", category.stream().map(c -> "?").toList()))
               .append(")");
            args.addAll(category);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        if (search != null && !search.isBlank()) {
            sql.append(" AND (description ILIKE ? OR merchant_name ILIKE ?)");
            args.add("%" + search + "%");
            args.add("%" + search + "%");
        }

        sql.append(" ORDER BY booked_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(size + 1);          // fetch one extra to detect more pages
        args.add((long) page * size);

        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, i) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", rs.getString("id"));
            m.put("bookedAt", rs.getTimestamp("booked_at").toInstant().toString());
            m.put("description", rs.getString("description"));
            m.put("merchantName", rs.getString("merchant_name"));
            m.put("amountMinor", rs.getLong("amount_minor"));
            m.put("currency", rs.getString("currency").trim());
            m.put("status", rs.getString("status"));
            m.put("category", rs.getString("category"));
            m.put("categorySource", rs.getString("category_source"));
            return m;
        }, args.toArray());

        boolean hasMore = rows.size() > size;
        if (hasMore) {
            rows = rows.subList(0, size);
        }

        Map<String, Object> out = new HashMap<>();
        out.put("items", rows);
        out.put("page", page);
        out.put("size", size);
        out.put("hasMore", hasMore);
        return out;
    }

    /** Another customer's transaction looks the same as one that does not exist. */
    @PatchMapping("/transactions/{id}/category")
    @Transactional
    public ResponseEntity<Void> recategorize(@CustomerId UUID customerId,
                                             @PathVariable UUID id,
                                             @RequestBody Map<String, String> body) {
        String category = body.get("category");
        if (category == null || category.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        int updated = jdbc.update("UPDATE read_model.categorized_transaction " +
                        "SET category = ?, category_source = 'MANUAL', projected_at = now() " +
                        "WHERE id = ? AND customer_id = ?",
                category, id, customerId);
        if (updated == 0) {
            return ResponseEntity.notFound().build();
        }
        // Keyed on account and dedup_key, which survive a rebuild of the read model. The id does not.
        jdbc.update("INSERT INTO read_model.category_override (account_id, dedup_key, category) " +
                        "SELECT account_id, dedup_key, category FROM read_model.categorized_transaction WHERE id = ? " +
                        "ON CONFLICT (account_id, dedup_key) " +
                        "DO UPDATE SET category = EXCLUDED.category, created_at = now()",
                id);
        return ResponseEntity.ok().build();
    }
}
