package com.openbanking.ingestion.web;

import com.openbanking.common.TransactionPayload;
import com.openbanking.ingestion.outbox.OutboxWriter;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Re-publishes history from raw_transaction, in original order, with no TrueLayer
 * calls. Rebuilds the read model from data we already hold.
 */
@RestController
public class AdminReplayController {

    /** from is inclusive, to is exclusive; both are optional UTC dates. */
    public record ReplayRequest(UUID accountId, LocalDate from, LocalDate to) {}

    private record Row(String dedupKey, TransactionPayload payload) {}

    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;

    public AdminReplayController(JdbcTemplate jdbc, OutboxWriter outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @PostMapping("/admin/replay")
    @Transactional
    public Map<String, Object> replay(@RequestBody ReplayRequest request) {
        if (request.accountId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "accountId is required");
        }

        // DROPPED rows are not in the read model, so replaying them would bring them back.
        StringBuilder sql = new StringBuilder(
                "SELECT dedup_key, amount_minor, currency, booked_at, description, " +
                        "       merchant_name, provider_category, status " +
                        "FROM write_model.raw_transaction WHERE account_id = ? AND status <> 'DROPPED'");
        List<Object> args = new ArrayList<>();
        args.add(request.accountId());
        if (request.from() != null) {
            sql.append(" AND booked_at >= ?");
            args.add(request.from().atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (request.to() != null) {
            sql.append(" AND booked_at < ?");
            args.add(request.to().atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        sql.append(" ORDER BY first_seen_at, booked_at");

        List<Row> rows = jdbc.query(sql.toString(), (rs, i) -> new Row(
                rs.getString("dedup_key"),
                new TransactionPayload(
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getTimestamp("booked_at").toInstant(),
                        rs.getString("description"),
                        rs.getString("merchant_name"),
                        rs.getString("provider_category"),
                        rs.getString("status"),
                        null)), args.toArray());

        rows.forEach(row -> outbox.ingested(request.accountId(), row.dedupKey(), row.payload()));
        return Map.of("republished", rows.size());
    }
}
