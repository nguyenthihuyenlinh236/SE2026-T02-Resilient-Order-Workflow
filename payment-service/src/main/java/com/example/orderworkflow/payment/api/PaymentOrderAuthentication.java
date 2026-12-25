package com.example.orderworkflow.payment.api;

import com.example.orderworkflow.payment.service.PaymentException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class PaymentOrderAuthentication implements WebMvcConfigurer, HandlerInterceptor {
    static final String CORRELATION = "X-Correlation-Id";
    static final String COMMAND = "X-Command-Id";
    static final String VERIFIED_CORRELATION = PaymentOrderAuthentication.class.getName() + ".correlation";

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,128}");
    private static final Pattern BEARER = Pattern.compile("Bearer ([A-Za-z0-9_-]{43,128})", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRACING = Pattern.compile("[!-~]{1,128}");
    private static final Pattern KEY = Pattern.compile("[!-~]{1,512}");

    private final byte[] orderToken;

    PaymentOrderAuthentication(@Value("${PAYMENT_INTERNAL_ORDER_TOKEN:}") String secret) {
        if (!secret.isEmpty() && !TOKEN.matcher(secret).matches()) {
            throw new IllegalArgumentException("Invalid Payment Order service credential format");
        }
        orderToken = secret.getBytes(StandardCharsets.US_ASCII);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/internal/v1/payments/**", PaymentJournalProofController.PATH,
                        "/internal/v1/operation-closures", "/internal/v1/operation-closures/**")
                .order(-1);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var credentials = request.getHeaders(HttpHeaders.AUTHORIZATION);
        var bearer = BEARER.matcher(credentials.hasMoreElements() ? credentials.nextElement() : "");
        if (credentials.hasMoreElements() || !bearer.matches() || orderToken.length == 0
                || !MessageDigest.isEqual(orderToken, bearer.group(1).getBytes(StandardCharsets.US_ASCII))) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            throw new PaymentException(401, "UNAUTHENTICATED", "Order service authentication is required");
        }

        boolean closurePost = "POST".equals(request.getMethod())
                && (request.getContextPath() + "/internal/v1/operation-closures").equals(request.getRequestURI());
        if (!closurePost) {
            for (String header : java.util.List.of("X-Closure-Intent-Id", "X-Closure-Command-Id", "X-Closure-Request-Hash")) {
                if (request.getHeaders(header).hasMoreElements()) {
                    throw new PaymentException(400, "VALIDATION_ERROR", "Closure headers are not permitted on this route");
                }
            }
        }

        String correlation = requireSingleHeader(request, CORRELATION, TRACING);
        request.setAttribute(VERIFIED_CORRELATION, correlation);
        response.setHeader(CORRELATION, correlation);
        if ("POST".equals(request.getMethod())) {
            requireSingleHeader(request, COMMAND, TRACING);
            requireSingleHeader(request, "Idempotency-Key", KEY);
        }
        return true;
    }

    private static String requireSingleHeader(HttpServletRequest request, String name, Pattern format) {
        var values = request.getHeaders(name);
        String value = values.hasMoreElements() ? values.nextElement() : "";
        if (values.hasMoreElements() || !format.matcher(value).matches()) {
            throw new PaymentException(400, "VALIDATION_ERROR", name + " must contain one valid value");
        }
        return value;
    }
}
