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
            @Value("${ORDER_DEMO_PASSWORD:}") String password) {
        return args -> {
            if (principalId.isEmpty() && username.isEmpty() && password.isEmpty()) return;
            if (principalId.isBlank() || username.isBlank() || password.isBlank()
                    || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
                throw new IllegalStateException("Demo user needs a principal ID, username and password (at most 72 bytes)");
            }
            jdbc.update("""
                    INSERT INTO users(principal_id, username, password_hash, display_name, roles, status)
                    VALUES (?, ?, ?, 'Demo customer', ARRAY['CUSTOMER'], 'ACTIVE')
                    ON CONFLICT DO NOTHING
                    """, principalId, username, encoder.encode(password));
        };
    }
}
