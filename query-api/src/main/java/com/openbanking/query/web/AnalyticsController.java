package com.openbanking.query.web;

import com.openbanking.query.auth.CustomerId;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Dates are UTC: from is inclusive, to is exclusive. Defaults to the last 30 days including today. */
@RestController
@RequestMapping("/api/analytics")
public class AnalyticsController {

    private static final String SETTLED_SPEND =
            "FROM read_model.categorized_transaction " +
                    "WHERE customer_id = ? AND booked_at >= ? AND booked_at < ? AND amount_minor < 0 AND status = 'SETTLED' ";

    private final JdbcTemplate jdbc;

    public AnalyticsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/spend-by-category")
    public List<Map<String, Object>> spendByCategory(
            @CustomerId UUID customerId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to) {
        Range range = Range.of(from, to);
        return jdbc.query(
                "SELECT category, SUM(-amount_minor) AS total_minor, COUNT(*) AS txn_count " +
                        SETTLED_SPEND +
                        "GROUP BY category ORDER BY total_minor DESC",
                (rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("category", rs.getString("category"));
                    m.put("totalMinor", rs.getLong("total_minor"));
                    m.put("txnCount", rs.getInt("txn_count"));
                    return m;
                }, customerId, range.start(), range.end());
    }

    @GetMapping("/spend-over-time")
    public List<Map<String, Object>> spendOverTime(
            @CustomerId UUID customerId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "day") String granularity) {
        Range range = Range.of(from, to);
        ChronoUnit step = switch (granularity) {
            case "week" -> ChronoUnit.WEEKS;
            case "month" -> ChronoUnit.MONTHS;
            default -> ChronoUnit.DAYS;
        };
        String unit = switch (step) {
            case WEEKS -> "week";
            case MONTHS -> "month";
            default -> "day";
        };

        // Bucket in UTC explicitly: date_trunc on a timestamptz uses the session time zone.
        Map<LocalDate, Long> totals = new HashMap<>();
        jdbc.query(
                "SELECT date_trunc('" + unit + "', booked_at AT TIME ZONE 'UTC')::date AS bucket, " +
                        "SUM(-amount_minor) AS total " + SETTLED_SPEND + "GROUP BY bucket",
                rs -> {
                    totals.put(rs.getObject("bucket", LocalDate.class), rs.getLong("total"));
                }, customerId, range.start(), range.end());

        // Zero-fill so the chart does not imply missing data where nothing was spent.
        LocalDate first = switch (step) {
            case WEEKS -> range.from().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTHS -> range.from().withDayOfMonth(1);
            default -> range.from();
        };
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalDate d = first; d.isBefore(range.to()); d = d.plus(1, step)) {
            out.add(Map.of("period", d.toString(), "totalMinor", totals.getOrDefault(d, 0L)));
        }
        return out;
    }

    private record Range(LocalDate from, LocalDate to) {
        static Range of(LocalDate from, LocalDate to) {
            LocalDate end = to != null ? to : LocalDate.now(ZoneOffset.UTC).plusDays(1);
            return new Range(from != null ? from : end.minusDays(30), end);
        }

        OffsetDateTime start() {
            return from.atStartOfDay().atOffset(ZoneOffset.UTC);
        }

        OffsetDateTime end() {
            return to.atStartOfDay().atOffset(ZoneOffset.UTC);
        }
    }
}
