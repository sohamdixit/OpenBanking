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

    private record Row(UUID customerId, String dedupKey, TransactionPayload payload) {}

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
                "SELECT c.customer_id, t.dedup_key, t.amount_minor, t.currency, t.booked_at, t.description, " +
                        "       t.merchant_name, t.provider_category, t.status " +
                        "FROM write_model.raw_transaction t " +
                        "JOIN write_model.account a ON a.id = t.account_id " +
                        "JOIN write_model.bank_connection c ON c.id = a.connection_id " +
                        "WHERE t.account_id = ? AND t.status <> 'DROPPED'");
        List<Object> args = new ArrayList<>();
        args.add(request.accountId());
        if (request.from() != null) {
            sql.append(" AND t.booked_at >= ?");
            args.add(request.from().atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (request.to() != null) {
            sql.append(" AND t.booked_at < ?");
            args.add(request.to().atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        sql.append(" ORDER BY t.first_seen_at, t.booked_at");

        List<Row> rows = jdbc.query(sql.toString(), (rs, i) -> new Row(
                rs.getObject("customer_id", UUID.class),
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

        rows.forEach(row -> outbox.ingested(row.customerId(), request.accountId(), row.dedupKey(), row.payload()));
        return Map.of("republished", rows.size());
    }
}
