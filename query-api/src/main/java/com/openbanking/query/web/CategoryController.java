package com.openbanking.query.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api")
public class CategoryController {

    private final JdbcTemplate jdbc;

    public CategoryController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/categories")
    public List<String> categories() {
        return jdbc.queryForList(
                "SELECT category FROM read_model.merchant_rule " +
                        "UNION SELECT 'UNCATEGORIZED' ORDER BY category", String.class);
    }
}
