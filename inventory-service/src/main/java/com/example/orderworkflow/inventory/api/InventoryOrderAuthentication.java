package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.service.InventoryException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class InventoryOrderAuthentication implements WebMvcConfigurer {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,128}");
    private static final Pattern BEARER = Pattern.compile("Bearer ([A-Za-z0-9_-]{43,128})", Pattern.CASE_INSENSITIVE);
    private final byte[] orderToken;

    InventoryOrderAuthentication(@Value("${INVENTORY_INTERNAL_ORDER_TOKEN:}") String secret) {
        if (!secret.isEmpty() && !TOKEN.matcher(secret).matches()) {
            throw new IllegalArgumentException("Invalid Inventory Order service credential format");
        }
        orderToken = secret.getBytes(StandardCharsets.US_ASCII);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authenticate(Set.of("POST"), false))
                .addPathPatterns("/api/v1/inventory/reservations", "/internal/v1/reservations",
                        "/internal/v1/reservations/{reservationId}/commit",
                        "/internal/v1/reservations/{reservationId}/release",
                        "/api/v1/inventory/reservations/{reservationId}/release",
                        "/internal/v1/orders/{orderId}/cancel", "/api/v1/inventory/orders/{orderId}/cancel").order(-1);
        registry.addInterceptor(authenticate(Set.of("POST"), true))
                .addPathPatterns("/internal/v1/operation-closures").order(-1);
        registry.addInterceptor(authenticate(Set.of("GET", "HEAD"), false))
                .addPathPatterns("/internal/v1/reservations/by-order/{orderId}", "/internal/v1/operations",
                        "/internal/v1/inventory/operations/{operationId}",
                        "/internal/v1/inventory/operations/by-idempotency-key/{key}",
                        "/internal/v1/operation-closures/{closureId}", InventoryJournalProofController.PATH).order(-1);
    }

    private HandlerInterceptor authenticate(Set<String> methods, boolean closurePost) {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!methods.contains(request.getMethod())) {
                    return true;
                }
                var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
                String authorization = headers.hasMoreElements() ? headers.nextElement() : "";
                var bearer = BEARER.matcher(authorization);
                if (headers.hasMoreElements() || !bearer.matches() || orderToken.length == 0
                        || !MessageDigest.isEqual(orderToken, bearer.group(1).getBytes(StandardCharsets.US_ASCII))) {
                    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                    throw new InventoryException(401, "UNAUTHENTICATED", "Order service authentication is required");
                }
                if (!closurePost && (
                        request.getHeader("X-Closure-Intent-Id") != null
                        || request.getHeader("X-Closure-Command-Id") != null
                        || request.getHeader("X-Closure-Request-Hash") != null)) {
                    throw new InventoryException(400, "VALIDATION_ERROR",
                            "Closure headers are only permitted on Closure POST");
                }
                return true;
            }
        };
    }
}
