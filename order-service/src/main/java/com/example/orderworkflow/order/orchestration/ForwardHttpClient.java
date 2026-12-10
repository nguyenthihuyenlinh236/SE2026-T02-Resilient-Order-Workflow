package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.SagaRecords.SagaStep;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.net.ssl.SSLContext;

/** Wire responses remain observations until independently verified by Evidence intake. */
public final class ForwardHttpClient {
    public record Observation(int httpStatus, ObjectNode response) { }

    private final URI origin;
    private final String credential;
    private final Duration timeout;
    private final ObjectMapper json;
    private final HttpClient client;

    public ForwardHttpClient(URI origin, String credential, Duration timeout, SSLContext trust, ObjectMapper json) {
        if (!"https".equalsIgnoreCase(origin.getScheme()) || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !List.of("", "/").contains(origin.getRawPath())
                || !credential.matches("[A-Za-z0-9_-]{43,128}")) {
            throw new IllegalArgumentException("Invalid service HTTPS origin or credential");
        }
        this.origin = origin;
        this.credential = credential;
        this.timeout = timeout;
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
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(wire))).build();
        var reply = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (reply.statusCode() != 200) return new Observation(reply.statusCode(), null);
        try {
            var result = CanonicalJson.object(json, reply.body());
            validate(step, business, result);
            return new Observation(200, result);
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid forward response", invalid);
        }
    }

    private static void validate(SagaStep step, ObjectNode business, ObjectNode result) {
        match(business, result, "orderId");
        String status = text(result, "status");
        switch (step.operation()) {
            case "RESERVE" -> {
                if ("RESERVED".equals(status)) {
                    match(business, result, "reservationId");
                    Instant.parse(text(result, "reservedAt"));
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
                for (String field : List.of("obligationId", "attemptId", "commandId", "amount", "currency")) {
                    match(business, result, field);
                }
                text(result, "paymentId");
                Instant.parse(text(result, "createdAt"));
                if (!result.path("retryable").isBoolean()) throw invalid();
                switch (status) {
                    case "SUCCEEDED" -> {
                        if (!"POSTED".equals(text(result, "debitEvidence"))) throw invalid();
                        Instant.parse(text(result, "capturedAt"));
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
                if (!"COMMITTED".equals(status)) throw invalid();
                match(business, result, "operation");
                match(business, result, "reservationId");
                match(business, result, "commitId");
                Instant.parse(text(result, "committedAt"));
            }
            default -> throw invalid();
        }
        if (!"RESERVE".equals(step.operation()) && !step.idempotencyKey().equals(text(result, "idempotencyKey"))) {
            throw invalid();
        }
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
