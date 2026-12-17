package com.example.orderworkflow.payment.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Payment-only Order read. A matching response supplies a binding, not effect authority. */
final class PaymentAttemptAuthorityClient {
    private static final String PATH = "/internal/v1/saga/capture-attempt-authorities/";
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,128}");

    private final HttpClient http;
    private final URI origin;
    private final String token;

    PaymentAttemptAuthorityClient(String origin, String token, Duration connectTimeout) {
        this(HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build(), origin, token);
    }

    PaymentAttemptAuthorityClient(HttpClient http, String origin, String token) {
        URI uri = URI.create(origin);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Order Attempt authority requires an HTTPS origin");
        }
        if (!TOKEN.matcher(token).matches()) throw new IllegalArgumentException("Invalid Payment credential");
        this.http = http;
        this.origin = uri;
        this.token = token;
    }

    CanonicalCaptureService.VerifiedAttempt lookup(CanonicalCaptureCommand command, Duration remaining) {
        if (remaining.isZero() || remaining.isNegative()
                || TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();

        long started = System.nanoTime();
        var request = HttpRequest.newBuilder(origin.resolve(PATH + command.intentId())).timeout(remaining)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .header("X-Correlation-Id", command.correlationId())
                .header("X-Command-Id", command.commandId().toString())
                .GET().build();
        var pending = http.sendAsync(request, response -> new PaymentOrderGateClient.BoundedBody());
        try {
            long waitNanos = remaining.toNanos() - (System.nanoTime() - started);
            if (waitNanos <= 0) throw new TimeoutException();
            var response = pending.get(waitNanos, TimeUnit.NANOSECONDS);
            var grant = switch (response.statusCode()) {
                case 200 -> CaptureAttemptBinding.verify(command, response.body());
                case 404 -> throw new PaymentException(404, "ATTEMPT_AUTHORITY_NOT_FOUND",
                        "Capture Attempt binding was not found");
                case 409 -> throw new PaymentException(409, "GATE_DENIED", "Capture Attempt was not admitted");
                default -> throw unavailable();
            };
            if (System.nanoTime() - started >= remaining.toNanos()) throw unavailable();
            return grant;
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw unavailable();
        } catch (ExecutionException e) {
            throw unavailable();
        }
    }

    private static PaymentException unavailable() {
        return new PaymentException(503, "SERVICE_UNAVAILABLE", "Order Attempt authority is unavailable");
    }
}
