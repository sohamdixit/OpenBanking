package com.openbanking.query.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/analytics")
public class AnalyticsController {

    private final JdbcTemplate jdbc;

    public AnalyticsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/spend-by-category")
    public List<Map<String, Object>> spendByCategory(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        OffsetDateTime[] range = range(from, to);
        return jdbc.query(
                "SELECT category, SUM(-amount_minor) AS total_minor, COUNT(*) AS txn_count " +
                        "FROM read_model.categorized_transaction " +
                        "WHERE booked_at >= ? AND booked_at < ? AND amount_minor < 0 AND status = 'SETTLED' " +
                        "GROUP BY category ORDER BY total_minor DESC",
                (rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("category", rs.getString("category"));
                    m.put("totalMinor", rs.getLong("total_minor"));
                    m.put("txnCount", rs.getInt("txn_count"));
                    return m;
                }, range[0], range[1]);
    }

    @GetMapping("/spend-over-time")
    public List<Map<String, Object>> spendOverTime(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "day") String granularity) {
        String g = switch (granularity) {
            case "week", "month", "day" -> granularity;
            default -> "day";
        };
        OffsetDateTime[] range = range(from, to);

        Map<String, Long> byBucket = new HashMap<>();
        jdbc.query(
                "SELECT date_trunc('" + g + "', booked_at) AS bucket, SUM(-amount_minor) AS total " +
                        "FROM read_model.categorized_transaction " +
                        "WHERE booked_at >= ? AND booked_at < ? AND amount_minor < 0 AND status = 'SETTLED' " +
                        "GROUP BY bucket ORDER BY bucket",
                rs -> {
                    OffsetDateTime b = rs.getTimestamp("bucket").toInstant().atOffset(ZoneOffset.UTC);
                    byBucket.put(b.toLocalDate().toString(), rs.getLong("total"));
                }, range[0], range[1]);

        // Zero-fill so the chart does not imply missing data where nothing was spent.
        ChronoUnit step = switch (g) {
            case "week" -> ChronoUnit.WEEKS;
            case "month" -> ChronoUnit.MONTHS;
            default -> ChronoUnit.DAYS;
        };
        List<Map<String, Object>> out = new ArrayList<>();
        LocalDate cursor = truncate(range[0].toLocalDate(), g);
        LocalDate end = range[1].toLocalDate();
        Map<String, Long> ordered = new LinkedHashMap<>();
        while (!cursor.isAfter(end)) {
            String key = cursor.toString();
            ordered.put(key, byBucket.getOrDefault(key, 0L));
            cursor = cursor.plus(1, step);
        }
        ordered.forEach((period, total) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("period", period);
            m.put("totalMinor", total);
            out.add(m);
        });
        return out;
    }

    private LocalDate truncate(LocalDate d, String g) {
        return switch (g) {
            case "week" -> d.minusDays((d.getDayOfWeek().getValue() + 6) % 7); // Monday start
            case "month" -> d.withDayOfMonth(1);
            default -> d;
        };
    }

    private OffsetDateTime[] range(String from, String to) {
        OffsetDateTime end = (to == null || to.isBlank())
                ? OffsetDateTime.now(ZoneOffset.UTC)
                : parse(to);
        OffsetDateTime start = (from == null || from.isBlank())
                ? end.minusDays(30)
                : parse(from);
        return new OffsetDateTime[]{start, end};
    }

    private OffsetDateTime parse(String s) {
        if (s.length() == 10) {
            return LocalDate.parse(s).atStartOfDay().atOffset(ZoneOffset.UTC);
        }
        return Instant.parse(s).atOffset(ZoneOffset.UTC);
    }
}
