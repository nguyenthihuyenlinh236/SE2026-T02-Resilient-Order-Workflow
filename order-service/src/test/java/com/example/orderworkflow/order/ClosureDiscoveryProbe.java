package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

// Test-only advisory query. No claim or I/O authority.
public final class ClosureDiscoveryProbe {
    private ClosureDiscoveryProbe() {}

    public static String lane(JdbcTemplate jdbc, UUID id) throws Exception {
        var sql = new org.springframework.core.io.ClassPathResource("capture-closure-page.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        UUID cursor = null;
        while (true) {
            var rows = jdbc.queryForList(sql, cursor, cursor, id);
            assertThat(rows).isNotEmpty().hasSizeLessThanOrEqualTo(20);
            for (var row : rows) {
                var next = (UUID) row.get("step_id");
                if (id.equals(next)) return (String) row.get("lane");
                if (cursor != null) assertThat(next.toString()).isGreaterThan(cursor.toString());
                cursor = next;
            }
        }
    }
}
