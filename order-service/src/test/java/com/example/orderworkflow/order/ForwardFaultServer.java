package com.example.orderworkflow.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.context.SmartLifecycle;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.ContentCachingResponseWrapper;

/** Test-loader only. Buffer the first actual COMMIT receipt until the driver kills this JVM. */
public final class ForwardFaultServer implements Filter {
    private final String replayId = System.getenv("REPLAY_ID");
    private volatile boolean replayed;

    public static void main(String[] args) throws Exception {
        var app = new SpringApplication(OrderServiceApplication.class);
        app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("lostReceipt", new ForwardFaultServer()));
        var context = app.run(args);
        AutonomousForwardFixture.verify(context.getBean(javax.sql.DataSource.class), System.getenv("ORDER_PIN"));
        if (!context.getBean("forwardDispatcher", SmartLifecycle.class).isRunning()) {
            throw new IllegalStateException("Dispatcher inactive");
        }
        Files.createFile(Path.of("ready"));
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var http = (HttpServletRequest) request;
        // Startup may race a GET retry. Lose that receipt too until the sender itself
        // replays POST. Never simulate a successful response or skip authentication.
        if (replayId != null && !replayed && "GET".equals(http.getMethod())
                && http.getRequestURI().equals("/internal/v1/saga/evidence/" + replayId)) {
            var lookup = new ContentCachingResponseWrapper((HttpServletResponse) response);
            chain.doFilter(request, lookup);
            if (lookup.getStatus() == 200) {
                ((HttpServletResponse) response).setStatus(503);
            } else {
                lookup.copyBodyToResponse();
            }
            return;
        }
        String key = http.getHeader("Idempotency-Key");
        if (!"POST".equals(http.getMethod()) || !"/internal/v1/saga/evidence".equals(http.getRequestURI())
                || key == null || !key.startsWith("evidence:inventory-service:COMMIT:")) {
            chain.doFilter(request, response);
            return;
        }
        var buffered = new ContentCachingResponseWrapper((HttpServletResponse) response);
        var input = new ContentCachingRequestWrapper(http, 65536);
        chain.doFilter(input, buffered);
        var receipt = new ObjectMapper().readTree(buffered.getContentAsByteArray());
        String disposition = replayId == null ? "ACCEPTED" : "DUPLICATE";
        if (buffered.getStatus() != 202 || !disposition.equals(receipt.path("disposition").asText())
                || !key.equals("evidence:inventory-service:COMMIT:" + receipt.path("evidenceId").asText() + ":v1")) {
            throw new ServletException("Unexpected COMMIT receipt");
        }
        var bytes = input.getContentAsByteArray();
        if (bytes.length == 0 || bytes.length >= 65536) throw new ServletException("Invalid envelope size");
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            hash.update((key + "\n" + http.getHeader("X-Command-Id") + "\n" + http.getHeader("X-Correlation-Id")
                    + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.writeString(Path.of("fingerprint"), java.util.HexFormat.of().formatHex(hash.digest(bytes)));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new ServletException(unavailable);
        }
        Files.writeString(Path.of("receipt"), receipt.required("receivedAt").asText());
        if (replayId != null) {
            replayed = true;
            buffered.copyBodyToResponse();
            return;
        }
        Files.writeString(Path.of("id"), receipt.required("evidenceId").asText());
        Files.createFile(Path.of("held"));
        try {
            Thread.sleep(Duration.ofSeconds(10).toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        throw new ServletException("Expected process crash before receipt");
    }
}
