package com.example.orderworkflow.order.security;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

final class AuthRequestGuard extends OncePerRequestFilter {
    static final String AUTHENTICATED_AT = AuthRequestGuard.class.getName() + ".authenticatedAt";
    private final PublicAccounts accounts;
    private final AuthSettings settings;
    private final ObjectMapper json;
    private final Clock clock;
    private final Map<String, int[]> sourceCounts = new HashMap<>();
    private Instant windowEnd = Instant.EPOCH;

    AuthRequestGuard(AuthSettings settings, ObjectMapper json, Clock clock, PublicAccounts accounts) {
        this.accounts = accounts;
        this.settings = settings;
        this.json = json;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var session = request.getSession(false);
        if (session != null && session.getAttribute(AUTHENTICATED_AT) instanceof Instant authenticatedAt
                && !clock.instant().isBefore(authenticatedAt.plus(settings.absoluteTimeout()))) {
            session.invalidate();
            SecurityContextHolder.clearContext();
        }

        if (request.getServletPath().startsWith("/api/v1/auth/")) {
            response.setHeader("Cache-Control", "no-store");
            if (!sameOrigin(request)) {
                OrderSecurity.writeError(json, response, 403, "FORBIDDEN", "Cross-origin authentication denied");
                return;
            }
            boolean login = "POST".equals(request.getMethod())
                    && "/api/v1/auth/login".equals(request.getServletPath());
            boolean csrf = "GET".equals(request.getMethod())
                    && "/api/v1/auth/csrf".equals(request.getServletPath());
            if ((login || csrf) && !allow(request.getRemoteAddr(), login)) {
                response.setHeader("Retry-After", Long.toString(settings.rateWindow().toSeconds()));
                OrderSecurity.writeError(json, response, 429, "RATE_LIMITED", "Too many requests");
                return;
            }
        }
        String path = request.getServletPath();
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof OrderPrincipal principal
                && (path.equals("/api/v1/auth/me") || path.equals("/api/v1/orders")
                    || path.equals("/api/v1/catalog/items"))) {
            try {
                if (!accounts.current(principal)) {
                    invalidate(request);
                    OrderSecurity.writeError(json, response, 401, "UNAUTHENTICATED", "Authentication required");
                    return;
                }
            } catch (DataAccessException unavailable) {
                OrderSecurity.writeError(json, response, 503, "SERVICE_UNAVAILABLE", "Authentication unavailable");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    static void invalidate(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) session.invalidate();
        SecurityContextHolder.clearContext();
    }

    private static boolean sameOrigin(HttpServletRequest request) {
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if ("cross-site".equals(fetchSite) || "same-site".equals(fetchSite)) return false;
        String origin = request.getHeader("Origin");
        if (origin == null) return true;
        try {
            URI uri = URI.create(origin);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
            int port = uri.getPort() == -1 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
            return request.getScheme().equalsIgnoreCase(uri.getScheme())
                    && request.getServerName().equalsIgnoreCase(uri.getHost()) && request.getServerPort() == port;
        } catch (IllegalArgumentException invalidOrigin) {
            return false;
        }
    }

    private synchronized boolean allow(String address, boolean login) {
        Instant now = clock.instant();
        if (!now.isBefore(windowEnd)) {
            sourceCounts.clear();
            windowEnd = now.plus(settings.rateWindow());
        }
        int[] counts = sourceCounts.get(address);
        if (counts == null) {
            if (sourceCounts.size() >= settings.rateSources()) return false;
            counts = new int[2];
            sourceCounts.put(address, counts);
        }
        int index = login ? 0 : 1;
        int limit = login ? settings.loginLimit() : settings.csrfLimit();
        if (counts[index] >= limit) return false;
        counts[index]++;
        return true;
    }
}
