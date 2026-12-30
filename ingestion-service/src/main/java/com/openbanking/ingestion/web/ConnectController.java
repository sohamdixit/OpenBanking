package com.openbanking.ingestion.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Connection status and expiry clocks, for the reconnect prompt. */
@RestController
public class ConnectController {

    private final JdbcTemplate jdbc;

    public ConnectController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/connections")
    public List<Map<String, Object>> connections() {
        return jdbc.queryForList(
                "SELECT id, provider_id, status, access_token_expires_at, consent_expires_at " +
                        "FROM write_model.bank_connection ORDER BY created_at");
    }
}
