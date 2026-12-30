package com.openbanking.query.web;

import com.openbanking.query.auth.CustomerId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class AccountController {

    private final JdbcTemplate jdbc;

    public AccountController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/accounts")
    public List<Map<String, Object>> accounts(@CustomerId UUID customerId) {
        return jdbc.query(
                "SELECT account_id, display_name, currency, connection_status, cadence_tier, " +
                        "       last_synced_at, consent_expires_at " +
                        "FROM read_model.account_summary WHERE customer_id = ? ORDER BY display_name",
                (rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("accountId", rs.getString("account_id"));
                    m.put("displayName", rs.getString("display_name"));
                    m.put("currency", rs.getString("currency").trim());
                    m.put("connectionStatus", rs.getString("connection_status"));
                    m.put("cadenceTier", rs.getString("cadence_tier"));
                    m.put("lastSyncedAt", str(rs.getTimestamp("last_synced_at")));
                    m.put("consentExpiresAt", str(rs.getTimestamp("consent_expires_at")));
                    return m;
                }, customerId);
    }

    private static String str(Timestamp ts) {
        return ts == null ? null : ts.toInstant().toString();
    }
}
