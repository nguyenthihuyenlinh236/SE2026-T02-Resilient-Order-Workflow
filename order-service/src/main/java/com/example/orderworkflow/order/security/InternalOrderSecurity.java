package com.example.orderworkflow.order.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
class InternalOrderSecurity {
    private static final Logger log = LoggerFactory.getLogger(InternalOrderSecurity.class);
    static final String TRACING_ATTRIBUTE = InternalOrderSecurity.class.getName() + ".tracing";
    static final String CORRELATION = "X-Correlation-Id";
    static final String COMMAND = "X-Command-Id";
    private static final Pattern TRACING_ID = Pattern.compile("[\\x21-\\x7E]{1,128}");

    record Tracing(String correlationId, String commandId) {}

    @Bean
    @Order(1)
    SecurityFilterChain orderServiceFilterChain(HttpSecurity http, ObjectMapper json,
            @Value("${ORDER_INTERNAL_INVENTORY_TOKEN:}") String inventoryToken,
            @Value("${ORDER_INTERNAL_PAYMENT_TOKEN:}") String paymentToken) throws Exception {
        var credentials = new ServiceCredentials(inventoryToken, paymentToken);
        return http.securityMatcher("/internal", "/internal/**")
                .securityContext(context -> context.securityContextRepository(new NullSecurityContextRepository()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .logout(logout -> logout.disable())
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors
                        .accessDeniedHandler((request, response, error) -> {
                            log.info("Order internal authorization denied service={} correlationId={}",
                                    SecurityContextHolder.getContext().getAuthentication().getName(),
                                    OrderSecurity.correlationId(response));
                            OrderSecurity.writeError(json, response, 403, "FORBIDDEN", "Access denied");
                        }))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.POST, "/internal/v1/saga/gate-invocations")
                        .hasAuthority(ServiceCredentials.GATE_INVOKE)
                        .requestMatchers(HttpMethod.GET, "/internal/v1/saga/gate-invocations/{invocationId}")
                        .hasAuthority(ServiceCredentials.GATE_READ)
                        .requestMatchers(HttpMethod.POST, "/internal/v1/saga/evidence")
                        .hasAuthority(ServiceCredentials.EVIDENCE_WRITE)
                        .requestMatchers(HttpMethod.GET, "/internal/v1/saga/evidence/{evidenceId}")
                        .hasAuthority(ServiceCredentials.EVIDENCE_READ)
                        .requestMatchers(HttpMethod.GET, "/internal/v1/saga/capture-attempt-authorities/{intentId}")
                        .hasAuthority(ServiceCredentials.CAPTURE_AUTHORITY_READ)
                        // Operator credentials are not provisioned by this checkpoint.
                        .requestMatchers(HttpMethod.GET, "/internal/v1/reconciliation/orders/{orderId}")
                        .hasAuthority("SERVICE_OPERATOR_RECONCILE")
                        .requestMatchers(HttpMethod.POST, "/internal/v1/reconciliation/orders/{orderId}/decisions")
                        .hasAuthority("SERVICE_OPERATOR_RECONCILE")
                        .anyRequest().denyAll())
                .addFilterBefore(new Authenticate(credentials, json), AuthorizationFilter.class)
                .addFilterAfter(new ValidateTracing(json), AuthorizationFilter.class)
                .build();
    }

    private static final class Authenticate extends OncePerRequestFilter {
        private final ServiceCredentials credentials;
        private final ObjectMapper json;

        private Authenticate(ServiceCredentials credentials, ObjectMapper json) {
            this.credentials = credentials;
            this.json = json;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            var caller = request.isSecure()
                    ? credentials.authenticate(singleHeader(request, HttpHeaders.AUTHORIZATION))
                    : java.util.Optional.<ServicePrincipal>empty();
            if (caller.isEmpty()) {
                log.info("Order internal authentication rejected correlationId={}", OrderSecurity.correlationId(response));
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                OrderSecurity.writeError(json, response, 401, "UNAUTHENTICATED", "Service authentication required");
                return;
            }
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    caller.get(), null, credentials.authorities(caller.get())));
            SecurityContextHolder.setContext(context);
            String correlation = tracingIdentifier(request, CORRELATION);
            if (correlation != null) response.setHeader(CORRELATION, correlation);
            log.info("Order internal authentication accepted service={} correlationId={}",
                    caller.get().serviceId(), OrderSecurity.correlationId(response));
            chain.doFilter(request, response);
        }
    }

    private static final class ValidateTracing extends OncePerRequestFilter {
        private final ObjectMapper json;

        private ValidateTracing(ObjectMapper json) {
            this.json = json;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (!("POST".equals(request.getMethod()) && "/internal/v1/saga/gate-invocations".equals(request.getServletPath()))
                    && (request.getHeader("X-Closure-Intent-Id") != null
                    || request.getHeader("X-Closure-Command-Id") != null
                    || request.getHeader("X-Closure-Request-Hash") != null)) {
                OrderSecurity.writeError(json, response, 400, "VALIDATION_ERROR", "Unexpected Closure headers");
                return;
            }
            // The allowlist above has only GET and POST. A command header is required for POST.
            String correlation = tracingIdentifier(request, CORRELATION);
            String command = tracingIdentifier(request, COMMAND);
            if (correlation == null || ("POST".equals(request.getMethod()) && command == null)) {
                log.info("Order internal tracing rejected correlationId={}", OrderSecurity.correlationId(response));
                OrderSecurity.writeError(json, response, 400, "VALIDATION_ERROR", "Invalid internal tracing headers");
                return;
            }
            request.setAttribute(TRACING_ATTRIBUTE, new Tracing(correlation, command));
            log.info("Order internal authorization accepted service={} correlationId={}",
                    SecurityContextHolder.getContext().getAuthentication().getName(), correlation);
            chain.doFilter(request, response);
        }
    }

    static String tracingIdentifier(HttpServletRequest request, String header) {
        String value = singleHeader(request, header);
        return value != null && TRACING_ID.matcher(value).matches() ? value : null;
    }

    private static String singleHeader(HttpServletRequest request, String header) {
        var values = Collections.list(request.getHeaders(header));
        return values.size() == 1 ? values.get(0) : null;
    }
}
