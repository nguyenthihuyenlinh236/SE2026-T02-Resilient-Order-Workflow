package com.example.orderworkflow.order.security;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class OrderSecurity {
    @Bean
    PasswordEncoder orderPasswordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    UserDetailsService orderUsers(JdbcTemplate jdbc) {
        return username -> jdbc.query("""
                SELECT principal_id, username, password_hash, display_name, roles
                FROM users WHERE username=? AND status='ACTIVE'
                """, (rs, row) -> new OrderPrincipal(rs.getString("principal_id"), rs.getString("username"),
                rs.getString("password_hash"), rs.getString("display_name"),
                (String[]) rs.getArray("roles").getArray()), username).stream().findFirst()
                .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
    }

    @Bean
    AuthenticationManager orderAuthenticationManager(UserDetailsService users, PasswordEncoder encoder) {
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return new ProviderManager(provider);
    }

    @Bean
    SecurityFilterChain orderSecurity(HttpSecurity http, ObjectMapper json) throws Exception {
        return http
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, error) ->
                                writeError(json, response, 401, "UNAUTHENTICATED", "Authentication required"))
                        .accessDeniedHandler((request, response, error) ->
                                writeError(json, response, 403, "FORBIDDEN", "Access denied")))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        // Issue #26 must install owner-scoped Create/Get before exposing these routes.
                        .anyRequest().denyAll())
                .build();
    }

    static void writeError(ObjectMapper json, HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), Map.of("error", Map.of(
                "code", code, "message", message, "details", java.util.List.of(), "retryable", false)));
    }
}
