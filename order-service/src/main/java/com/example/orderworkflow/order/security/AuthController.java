package com.example.orderworkflow.order.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String SESSION_COOKIE = "ROWSESSION";

    private final AuthenticationManager authentication;
    private final HttpSessionSecurityContextRepository contexts;
    private final HttpSessionCsrfTokenRepository csrfTokens;
    private final AuthSettings settings;
    private final Clock clock;
    private final ObjectMapper json;

    AuthController(AuthenticationManager authentication, HttpSessionSecurityContextRepository contexts,
            HttpSessionCsrfTokenRepository csrfTokens, AuthSettings settings, Clock clock, ObjectMapper json) {
        this.authentication = authentication;
        this.contexts = contexts;
        this.csrfTokens = csrfTokens;
        this.settings = settings;
        this.clock = clock;
        this.json = json;
    }

    record CsrfResponse(String headerName, String token) {}

    @GetMapping("/csrf")
    CsrfResponse csrf(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
        String value = token.getToken();
        cookie(request, response, CSRF_COOKIE, value, null);
        return new CsrfResponse(token.getHeaderName(), value);
    }

    record LoginRequest(String username, String password) {
        @Override
        public String toString() {
            return "LoginRequest[credentials redacted]";
        }
    }

    @PostMapping("/login")
    void login(@RequestBody LoginRequest body, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        if (!request.isSecure()) {
            OrderSecurity.writeError(json, response, 403, "FORBIDDEN", "HTTPS required for login");
            return;
        }
        if (body.username() == null || body.username().isBlank() || body.username().length() > 128
                || body.password() == null || body.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            invalidCredentials(response);
            return;
        }
        try {
            var account = authentication.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(body.username(), body.password()));
            request.getSession().setAttribute(AuthRequestGuard.AUTHENTICATED_AT, clock.instant());
            request.changeSessionId();
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(account);
            SecurityContextHolder.setContext(context);
            contexts.saveContext(context, request, response);
            var newToken = csrfTokens.generateToken(request);
            csrfTokens.saveToken(newToken, request, response);
            cookie(request, response, CSRF_COOKIE, newToken.getToken(), null);
            response.setStatus(204);
            log.info("Order login accepted correlationId={}", OrderSecurity.correlationId(response));
        } catch (org.springframework.security.authentication.BadCredentialsException invalid) {
            invalidCredentials(response);
        } catch (AuthenticationException unavailable) {
            OrderSecurity.writeError(json, response, 503, "SERVICE_UNAVAILABLE", "Authentication unavailable");
        }
    }

    @PostMapping("/logout")
    void logout(HttpServletRequest request, HttpServletResponse response) {
        new org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler()
                .logout(request, response, SecurityContextHolder.getContext().getAuthentication());
        cookie(request, response, SESSION_COOKIE, "", Duration.ZERO);
        cookie(request, response, CSRF_COOKIE, "", Duration.ZERO);
        response.setStatus(204);
        log.info("Order logout completed correlationId={}", OrderSecurity.correlationId(response));
    }

    record MeResponse(String principalId, String displayName, List<String> roles) {}

    @GetMapping("/me")
    MeResponse me(@AuthenticationPrincipal OrderPrincipal principal) {
        return new MeResponse(principal.principalId(), principal.displayName(), principal.roles());
    }

    private void invalidCredentials(HttpServletResponse response) throws IOException {
        OrderSecurity.writeError(json, response, 401, "INVALID_CREDENTIALS", "Invalid credentials");
        log.info("Order login rejected correlationId={}", OrderSecurity.correlationId(response));
    }

    private void cookie(HttpServletRequest request, HttpServletResponse response, String name, String value, Duration age) {
        var cookie = ResponseCookie.from(name, value).httpOnly(true)
                .secure(request.isSecure() || settings.secureCookies()).sameSite("Lax").path("/");
        if (age != null) cookie.maxAge(age);
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.build().toString());
    }
}
