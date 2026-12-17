package com.example.orderworkflow.payment.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PaymentOrderGateClient {
    private static final String PATH = "/internal/v1/saga/gate-invocations";
    private static final Set<String> RESPONSE_FIELDS = Set.of(
            "invocationId", "decisionId", "decision", "reasonCode", "decidedAt", "generation");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,128}");
    private static final Pattern REASON = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final HttpClient http;
    private final URI endpoint;
    private final String token;
    private final Duration timeout;

    @Autowired
    public PaymentOrderGateClient(@Value("${PAYMENT_ORDER_GATE_ORIGIN:}") String origin,
            @Value("${ORDER_INTERNAL_PAYMENT_TOKEN:}") String token,
            @Value("${PAYMENT_ORDER_GATE_CONNECT_TIMEOUT_MS:500}") long connectTimeoutMs,
            @Value("${PAYMENT_ORDER_GATE_TIMEOUT_MS:1500}") long timeoutMs) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER).build(), origin, token, Duration.ofMillis(timeoutMs));
        if (connectTimeoutMs > timeoutMs) {
            throw new IllegalArgumentException("Order Gate connect timeout must fit within the exchange deadline");
        }
    }

    PaymentOrderGateClient(HttpClient http, String origin, String token, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero() || timeout.toMillis() < 1) {
            throw new IllegalArgumentException("Order Gate exchange timeout must be positive");
        }
        if (!token.isEmpty() && !TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("Invalid Payment credential for Order Gate");
        }
        this.http = http;
        this.endpoint = origin.isEmpty() ? null : gateEndpoint(origin);
        this.token = token;
        this.timeout = timeout;
    }

    /** Invocation and target transaction IDs belong to the caller's current local transaction. */
    public void requireAccepted(CanonicalCaptureCommand command, UUID invocationId, UUID targetTransactionId) {
        requireAccepted(command, invocationId, targetTransactionId, timeout);
    }

    void requireAccepted(CanonicalCaptureCommand command, UUID invocationId, UUID targetTransactionId,
            Duration remaining) {
        if (endpoint == null || token.isEmpty()) throw unavailable();
        Duration limit = remaining.compareTo(timeout) < 0 ? remaining : timeout;
        if (limit.isZero() || limit.isNegative()) throw unavailable();
        long started = System.nanoTime();
        var body = JSON.createObjectNode()
                .put("invocationId", invocationId.toString())
                .put("orderId", command.orderId())
                .put("intentId", command.intentId().toString())
                .put("operation", "CAPTURE")
                .put("commandId", command.commandId().toString())
                .put("targetTransactionId", targetTransactionId.toString())
                .put("attemptId", command.attemptId().toString())
                .put("payloadHash", command.payloadHash())
                .put("claimToken", command.claimToken().toString())
                .put("generation", command.generation())
                .put("destinationService", "payment-service");
        var request = HttpRequest.newBuilder(endpoint).timeout(limit)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-Correlation-Id", command.correlationId())
                .header("X-Command-Id", command.commandId().toString())
                .header("Idempotency-Key", "gate:" + command.intentId() + ":" + targetTransactionId + ":v1")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var pending = http.sendAsync(request, response -> new BoundedBody());
        try {
            long waitNanos = limit.toNanos() - (System.nanoTime() - started);
            if (waitNanos <= 0) throw new TimeoutException();
            var response = pending.get(waitNanos, TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200) throw unavailable();
            verifyResponse(response.body(), invocationId, command.generation());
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

    private static URI gateEndpoint(String origin) {
        var uri = URI.create(origin);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Order Gate origin must be an HTTPS origin");
        }
        return uri.resolve(PATH);
    }

    private static void verifyResponse(byte[] wire, UUID invocationId, long expectedGeneration) {
        try {
            var body = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(wire)).toString());
            if (body == null || !body.isObject() || body.size() != RESPONSE_FIELDS.size()
                    || RESPONSE_FIELDS.stream().anyMatch(field -> !body.has(field))) {
                throw unavailable();
            }
            var generation = body.path("generation");
            String decidedAt = body.path("decidedAt").textValue();
            if (!invocationId.toString().equals(body.path("invocationId").textValue())
                    || !canonicalUuid(body.path("decisionId"))
                    || !generation.isIntegralNumber() || !generation.canConvertToLong()
                    || generation.longValue() != expectedGeneration || decidedAt == null || !decidedAt.endsWith("Z")) {
                throw unavailable();
            }
            Instant.parse(decidedAt);
            var reason = body.path("reasonCode");
            String decision = body.path("decision").textValue();
            if ("ACCEPTED".equals(decision) && reason.isNull()) return;
            if ("DENIED".equals(decision) && reason.isTextual() && REASON.matcher(reason.textValue()).matches()) {
                throw new PaymentException(409, "GATE_DENIED", "Order Gate denied the Capture invocation");
            }
            throw unavailable();
        } catch (IOException | DateTimeParseException e) {
            throw unavailable();
        }
    }

    private static boolean canonicalUuid(JsonNode node) {
        if (!node.isTextual()) return false;
        try {
            return UUID.fromString(node.textValue()).toString().equals(node.textValue());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static PaymentException unavailable() {
        return new PaymentException(503, "SERVICE_UNAVAILABLE", "Order Gate could not authorize this Capture transaction");
    }

    static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Order response is too large"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }
}
