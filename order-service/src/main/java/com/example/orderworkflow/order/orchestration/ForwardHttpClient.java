package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.SagaRecords.SagaStep;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;

/** Wire responses remain observations until independently verified by Evidence intake. */
public final class ForwardHttpClient {
    public record Observation(int httpStatus, ObjectNode response) { }

    private static final int DEFAULT_MAX_RESPONSE_BYTES = 64 * 1024;
    private static final Set<String> RESERVE_FIELDS = Set.of(
            "orderId", "reservationId", "status", "reasonCode", "reservedAt");
    private static final Set<String> CAPTURE_FIELDS = Set.of("orderId", "obligationId", "attemptId", "commandId",
            "amount", "currency", "paymentId", "createdAt", "retryable", "status", "debitEvidence",
            "capturedAt", "reasonCode", "idempotencyKey");
    private static final Set<String> COMMIT_FIELDS = Set.of(
            "operation", "orderId", "reservationId", "commitId", "committedAt", "status", "idempotencyKey");

    private final URI origin;
    private final String credential;
    private final Duration timeout;
    private final long timeoutNanos;
    private final int maxResponseBytes;
    private final ObjectMapper json;
    private final HttpClient client;

    public ForwardHttpClient(URI origin, String credential, Duration timeout, SSLContext trust, ObjectMapper json) {
        this(origin, credential, timeout, DEFAULT_MAX_RESPONSE_BYTES, trust, json);
    }

    public ForwardHttpClient(URI origin, String credential, Duration timeout, int maxResponseBytes,
            SSLContext trust, ObjectMapper json) {
        if (timeout.isZero() || timeout.isNegative() || maxResponseBytes <= 0) {
            throw new IllegalArgumentException("Forward response limits must be positive");
        }
        if (!"https".equalsIgnoreCase(origin.getScheme()) || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !List.of("", "/").contains(origin.getRawPath())
                || !credential.matches("[A-Za-z0-9_-]{43,128}")) {
            throw new IllegalArgumentException("Invalid service HTTPS origin or credential");
        }
        this.origin = origin;
        this.credential = credential;
        this.timeout = timeout;
        this.timeoutNanos = timeout.toNanos();
        this.maxResponseBytes = maxResponseBytes;
        this.json = json;
        this.client = HttpClient.newBuilder().connectTimeout(timeout).sslContext(trust)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public Observation send(SagaStep step, UUID token, long generation) throws IOException, InterruptedException {
        var business = CanonicalJson.object(json, step.requestPayload().getBytes(StandardCharsets.UTF_8));
        String path = switch (step.operation()) {
            case "RESERVE" -> "/internal/v1/reservations";
            case "CAPTURE" -> "/internal/v1/payments/captures";
            case "COMMIT" -> "/internal/v1/reservations/"
                    + URLEncoder.encode(text(business, "reservationId"), StandardCharsets.UTF_8).replace("+", "%20")
                    + "/commit";
            default -> throw new IllegalArgumentException("Unsupported forward operation");
        };
        if (!step.operation().equals(text(business, "operation"))
                || !CanonicalJson.sha256(business).equals(step.payloadHash())) {
            throw new IllegalArgumentException("Persisted command hash or operation mismatch");
        }
        var wire = business.deepCopy();
        wire.remove("operation");
        wire.put("commandId", step.commandId().toString());
        wire.put("correlationId", step.correlationId());
        wire.put("claimToken", token.toString());
        wire.put("generation", generation);
        wire.put("payloadHash", step.payloadHash());
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(timeout)
                .header("Authorization", "Bearer " + credential)
                .header("X-Correlation-Id", step.correlationId())
                .header("X-Command-Id", step.commandId().toString())
                .header("Idempotency-Key", step.idempotencyKey())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(wire))).build();
        long started = System.nanoTime();
        var pending = client.sendAsync(request, headers -> new BoundedBody(maxResponseBytes));
        HttpResponse<byte[]> reply;
        try {
            reply = pending.get(timeoutNanos - (System.nanoTime() - started), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            pending.cancel(true);
            throw new HttpTimeoutException("Forward response deadline exceeded");
        } catch (ExecutionException unavailable) {
            if (unavailable.getCause() instanceof IOException failure) throw failure;
            throw new IOException("Forward response unavailable", unavailable.getCause());
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            throw interrupted;
        }
        if (reply.statusCode() != 200) return new Observation(reply.statusCode(), null);
        try {
            var result = CanonicalJson.object(json, reply.body());
            validate(step, business, result);
            return new Observation(200, result);
        } catch (IOException | RuntimeException invalid) {
            throw new IOException("Invalid forward response", invalid);
        }
    }

    private static void validate(SagaStep step, ObjectNode business, ObjectNode result) {
        identifier(result, "orderId");
        match(business, result, "orderId");
        String status = text(result, "status");
        switch (step.operation()) {
            case "RESERVE" -> {
                exactFields(result, RESERVE_FIELDS);
                if ("RESERVED".equals(status)) {
                    identifier(result, "reservationId");
                    match(business, result, "reservationId");
                    timestamp(result, "reservedAt");
                    requireNull(result, "reasonCode");
                } else if ("REJECTED".equals(status)) {
                    requireNull(result, "reservationId");
                    requireNull(result, "reservedAt");
                    if (!Set.of("INVENTORY_NOT_AVAILABLE", "PRODUCT_NOT_FOUND", "ORDER_ALREADY_RELEASED")
                            .contains(text(result, "reasonCode"))) throw invalid();
                } else {
                    throw invalid();
                }
            }
            case "CAPTURE" -> {
                exactFields(result, CAPTURE_FIELDS);
                for (String field : List.of("obligationId", "attemptId", "commandId")) {
                    String value = text(result, field);
                    if (!UUID.fromString(value).toString().equals(value)) throw invalid();
                    match(business, result, field);
                }
                String amount = text(result, "amount");
                if (!amount.matches("(0|[1-9][0-9]{0,11})([.][0-9]{1,2})?")
                        || new BigDecimal(amount).signum() <= 0
                        || new BigDecimal(amount).compareTo(new BigDecimal(text(business, "amount"))) != 0
                        || !"VND".equals(text(result, "currency"))) throw invalid();
                match(business, result, "currency");
                identifier(result, "paymentId");
                timestamp(result, "createdAt");
                if (!result.path("retryable").isBoolean()) throw invalid();
                switch (status) {
                    case "SUCCEEDED" -> {
                        if (!"POSTED".equals(text(result, "debitEvidence"))) throw invalid();
                        timestamp(result, "capturedAt");
                        requireNull(result, "reasonCode");
                    }
                    case "FAILED" -> {
                        if (!"NO_DEBIT".equals(text(result, "debitEvidence"))) throw invalid();
                        text(result, "reasonCode");
                        requireNull(result, "capturedAt");
                    }
                    case "IN_PROGRESS" -> {
                        requireNull(result, "debitEvidence");
                        requireNull(result, "capturedAt");
                        requireNull(result, "reasonCode");
                    }
                    default -> throw invalid();
                }
            }
            case "COMMIT" -> {
                exactFields(result, COMMIT_FIELDS);
                identifier(result, "reservationId");
                identifier(result, "commitId");
                if (!"COMMITTED".equals(status)) throw invalid();
                match(business, result, "operation");
                match(business, result, "reservationId");
                match(business, result, "commitId");
                timestamp(result, "committedAt");
            }
            default -> throw invalid();
        }
        if (!"RESERVE".equals(step.operation()) && !step.idempotencyKey().equals(text(result, "idempotencyKey"))) {
            throw invalid();
        }
    }

    private static void exactFields(ObjectNode result, Set<String> fields) {
        if (result.size() != fields.size() || !fields.stream().allMatch(result::has)) throw invalid();
    }

    private static void identifier(JsonNode result, String field) {
        if (!text(result, field).matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) throw invalid();
    }

    private static void timestamp(JsonNode result, String field) {
        String value = text(result, field);
        if (!value.endsWith("Z")) throw invalid();
        Instant.parse(value);
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedBody(int limit) {
            this.limit = limit;
        }

        @Override public CompletableFuture<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Forward response exceeds byte limit"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable failure) { body.completeExceptionally(failure); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }

    private static void match(JsonNode request, JsonNode result, String field) {
        if (!text(request, field).equals(text(result, field))) throw invalid();
    }

    private static String text(JsonNode object, String field) {
        var value = object.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) throw invalid();
        return value.textValue();
    }

    private static void requireNull(JsonNode object, String field) {
        if (!object.path(field).isNull()) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Forward command or result does not match its contract");
    }
}
