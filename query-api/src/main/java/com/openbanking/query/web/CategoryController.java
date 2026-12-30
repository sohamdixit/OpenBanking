package com.openbanking.query.web;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api")
public class CategoryController {

    private static final List<String> BASE = List.of(
            "Groceries", "Transport", "Shopping", "Eating Out", "Entertainment",
            "Bills", "Health", "Income", "UNCATEGORIZED");

    private final JdbcTemplate jdbc;

    public CategoryController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/categories")
    public List<String> categories() {
        List<String> fromRules = jdbc.queryForList(
                "SELECT DISTINCT category FROM read_model.merchant_rule ORDER BY category", String.class);
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(BASE);
        all.addAll(fromRules);
        return new java.util.ArrayList<>(all);
    }
}
