package com.openbanking.ingestion.web;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Manual "sync now": sets next_poll_at = now(). The scheduler does the actual work. */
@RestController
public class SyncController {

    private final JdbcTemplate jdbc;

    public SyncController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostMapping("/accounts/{accountId}/sync")
    public ResponseEntity<Void> sync(@PathVariable String accountId) {
        jdbc.update("UPDATE write_model.account SET next_poll_at = now() WHERE id = ?",
                UUID.fromString(accountId));
        jdbc.update("UPDATE read_model.account_summary SET last_synced_at = now() WHERE account_id = ?",
                UUID.fromString(accountId));
        return ResponseEntity.accepted().build();
    }
}
