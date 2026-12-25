package com.example.orderworkflow.order.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration(proxyBeanMethods = false)
@Profile("demo")
class DemoUsers {
    @Bean
    ApplicationRunner seedDemoUser(JdbcTemplate jdbc, PasswordEncoder encoder,
            @Value("${ORDER_DEMO_PRINCIPAL_ID:}") String principalId,
            @Value("${ORDER_DEMO_USERNAME:}") String username,
            @Value("${ORDER_DEMO_PASSWORD:}") String password,
            @Value("${ORDER_DEMO_OPERATOR_PRINCIPAL_ID:}") String operatorId,
            @Value("${ORDER_DEMO_OPERATOR_USERNAME:}") String operatorName,
            @Value("${ORDER_DEMO_OPERATOR_PASSWORD:}") String operatorPassword) {
        return args -> {
            insert(jdbc, encoder, principalId, username, password, PublicAccounts.Identity.CUSTOMER);
            insert(jdbc, encoder, operatorId, operatorName, operatorPassword, PublicAccounts.Identity.OPERATOR);
        };
    }

    private static void insert(JdbcTemplate jdbc, PasswordEncoder encoder, String principalId, String username,
            String password, PublicAccounts.Identity role) {
        if (principalId.isEmpty() && username.isEmpty() && password.isEmpty()) return;
        if (principalId.isBlank() || username.isBlank() || password.isBlank()
                || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("Demo user needs a principal ID, username and password (at most 72 bytes)");
        }
        jdbc.update("""
                INSERT INTO users(principal_id, username, password_hash, display_name, roles, status)
                VALUES (?, ?, ?, ?, ARRAY[?]::text[], 'ACTIVE')
                ON CONFLICT DO NOTHING
                """, principalId, username, encoder.encode(password),
                role == PublicAccounts.Identity.CUSTOMER ? "Demo customer" : "Demo operator", role.name());
    }
}
