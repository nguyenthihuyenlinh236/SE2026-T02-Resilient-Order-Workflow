package com.example.orderworkflow.order;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

// Exercises the old adapter's validation and persistence behavior only in its regression suite.
@TestConfiguration(proxyBeanMethods = false)
class LegacyOrderHttpFixture {
    @Bean
    @Order(0)
    SecurityFilterChain legacyOrderRegressionRoutes(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/v1/orders", "/api/v1/orders/*")
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(routes -> routes.anyRequest().permitAll())
                .build();
    }
}
