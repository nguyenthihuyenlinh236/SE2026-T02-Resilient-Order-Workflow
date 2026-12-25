package com.example.orderworkflow.order.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuthSettings.class)
class OrderSecurity {
    private static final java.util.regex.Pattern ATTEMPT_PATH =
            java.util.regex.Pattern.compile("/api/v1/orders/[^/]+/payment-attempts");

    static boolean isAttemptPost(HttpServletRequest request) {
        return "POST".equals(request.getMethod()) && ATTEMPT_PATH.matcher(request.getServletPath()).matches();
    }

    @Bean
    PasswordEncoder orderPasswordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    AuthenticationManager orderAuthenticationManager(UserDetailsService users, PasswordEncoder encoder) {
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return new ProviderManager(provider);
    }

    @Bean
    ServletListenerRegistrationBean<HttpSessionListener> orderIdleTimeout(
            @Value("${server.servlet.session.timeout}") Duration timeout) {
        if (timeout.toSeconds() < 1 || timeout.toSeconds() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Order session idle timeout must be a positive number of seconds");
        }
        return new ServletListenerRegistrationBean<>(new HttpSessionListener() {
            @Override
            public void sessionCreated(HttpSessionEvent event) {
                event.getSession().setMaxInactiveInterval((int) timeout.toSeconds());
            }
        });
    }

    @Bean
    Clock orderAuthClock() {
        return Clock.systemUTC();
    }

    @Bean
    HttpSessionSecurityContextRepository orderSecurityContexts() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    HttpSessionCsrfTokenRepository orderCsrfTokens() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    SecurityFilterChain orderSecurityFilterChain(HttpSecurity http, ObjectMapper json, AuthSettings settings, Clock clock,
            HttpSessionSecurityContextRepository contexts, HttpSessionCsrfTokenRepository tokens,
            PublicAccounts accounts, @Value("${order.payment-attempt.http-enabled:false}") boolean attemptEnabled)
            throws Exception {
        var masking = new XorCsrfTokenRequestAttributeHandler();
        var headerOnly = new CsrfTokenRequestHandler() {
            @Override
            public void handle(HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> token) {
                masking.handle(request, response, token);
            }

            @Override
            public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
                return request.getHeader(token.getHeaderName()) == null ? null
                        : masking.resolveCsrfTokenValue(request, token);
            }
        };
        return http
                .securityContext(context -> context.securityContextRepository(contexts))
                .csrf(csrf -> csrf.csrfTokenRepository(tokens).csrfTokenRequestHandler(headerOnly))
                .logout(logout -> logout.disable())
                .addFilterBefore(new AuthRequestGuard(settings, json, clock, accounts, attemptEnabled), CsrfFilter.class)
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, error) ->
                                writeError(json, response, 401, "UNAUTHENTICATED", "Authentication required"))
                        .accessDeniedHandler((request, response, error) -> {
                            var authentication = SecurityContextHolder.getContext().getAuthentication();
                            if (("POST".equals(request.getMethod()) && "/api/v1/orders".equals(request.getServletPath())
                                    || attemptEnabled && isAttemptPost(request))
                                    && (authentication == null || authentication instanceof AnonymousAuthenticationToken)) {
                                writeError(json, response, 401, "UNAUTHENTICATED", "Authentication required");
                                return;
                            }
                            writeError(json, response, 403, "FORBIDDEN", "Access denied");
                        }))
                .authorizeHttpRequests(routes -> {
                    routes
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/logout").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/me")
                            .hasAnyAuthority("PUBLIC_CUSTOMER", "PUBLIC_OPERATOR")
                        .requestMatchers(HttpMethod.GET, "/api/v1/orders/{orderId}")
                            .hasAnyAuthority("PUBLIC_CUSTOMER", "PUBLIC_OPERATOR")
                        .requestMatchers(HttpMethod.POST, "/api/v1/orders").hasAuthority("PUBLIC_CUSTOMER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/catalog/items").hasAuthority("PUBLIC_CUSTOMER");
                    if (attemptEnabled) {
                        routes.requestMatchers(OrderSecurity::isAttemptPost).hasAuthority("PUBLIC_CUSTOMER");
                    }
                    routes.anyRequest().denyAll();
                })
                .build();
    }

    static void writeError(ObjectMapper json, HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        String correlationId = correlationId(response);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), Map.of("error", Map.of(
                "code", code, "message", message, "correlationId", correlationId,
                "details", java.util.List.of(), "retryable", status == 503 || status == 429)));
    }
    static String correlationId(HttpServletResponse response) {
        String existing = response.getHeader("X-Correlation-Id");
        if (existing != null) return existing;
        String generated = java.util.UUID.randomUUID().toString();
        response.setHeader("X-Correlation-Id", generated);
        return generated;
    }
}
