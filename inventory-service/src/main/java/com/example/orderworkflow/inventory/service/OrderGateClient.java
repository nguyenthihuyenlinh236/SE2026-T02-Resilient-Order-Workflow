package com.example.orderworkflow.inventory.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class OrderGateClient {
    private static final String PATH = "/internal/v1/saga/gate-invocations";
    private static final Set<String> RESPONSE_FIELDS = Set.of(
            "invocationId", "decisionId", "decision", "reasonCode", "decidedAt", "generation");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,128}");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public enum Operation { RESERVE, COMMIT, RELEASE, CANCEL, CLOSURE }

    public record Invocation(UUID invocationId, String orderId, UUID intentId, Operation operation,
            UUID commandId, String targetTransactionId, String payloadHash, UUID claimToken, long generation) {}

    private final HttpClient http;
    private final URI endpoint;
    private final String token;
    private final Duration timeout;

    @Autowired
    public OrderGateClient(@Value("${INVENTORY_ORDER_GATE_ORIGIN:}") String origin,
            @Value("${ORDER_INTERNAL_INVENTORY_TOKEN:}") String token,
            @Value("${INVENTORY_ORDER_GATE_CONNECT_TIMEOUT_MS:500}") long connectTimeoutMs,
            @Value("${INVENTORY_ORDER_GATE_TIMEOUT_MS:1500}") long timeoutMs) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER).build(), origin, token, Duration.ofMillis(timeoutMs));
    }

    OrderGateClient(HttpClient http, String origin, String token, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero() || timeout.toMillis() < 1) {
            throw new IllegalArgumentException("Order Gate timeout must be positive");
        }
        this.http = http;
        this.timeout = timeout;
        this.endpoint = origin.isEmpty() ? null : gateEndpoint(origin);
        if (!token.isEmpty() && !TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("Invalid Inventory credential for Order Gate");
        }
        this.token = token;
    }

    /** Requires a matching ACCEPTED response for the supplied local transaction invocation. */
    public void requireAccepted(Invocation invocation, String correlationId) {
        if (invocation != null && invocation.operation() == Operation.CANCEL) {
            throw new IllegalArgumentException("CANCEL requires a fresh locked owner invocation");
        }
        send(invocation, correlationId, null);
    }

    // Only the locked owner adapter may dispatch CANCEL. Never accept caller-selected invocation IDs.
    AcceptedDecision sendCancel(ForwardInventoryEnvelope.Cancel cancel) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Cancel Gate requires an active owner transaction");
        }
        var id = cancel.identity();
        var fence = cancel.fence();
        var invocation = new Invocation(UUID.randomUUID(), id.orderId(), UUID.fromString(id.intentId()),
                Operation.CANCEL, UUID.fromString(id.commandId()), UUID.randomUUID().toString(), id.hash(),
                fence.claimToken(), fence.generation());
        return send(invocation, fence.correlationId(), null);
    }

    public record AcceptedDecision(UUID invocationId, String targetTransactionId, UUID decisionId,
            Instant decidedAt, long generation) {}

    /** Called once under the owner guard for a new target transaction; never for historical replay. */
    public AcceptedDecision requireClosureAccepted(String orderId, UUID closureIntent, UUID closureCommand,
            String originalHash, String closureHash, UUID claimToken, long generation, String correlationId) {
        if (closureHash == null || !HASH.matcher(closureHash).matches()) {
            throw new InventoryException(400, "INVALID_PAYLOAD_HASH", "Invalid Closure request hash");
        }
        var invocation = new Invocation(UUID.randomUUID(), orderId, closureIntent, Operation.CLOSURE,
                closureCommand, UUID.randomUUID().toString(), originalHash, claimToken, generation);
        return send(invocation, correlationId, closureHash);
    }

    private AcceptedDecision send(Invocation invocation, String correlationId, String closureHash) {
        if (endpoint == null || token.isEmpty()) throw unavailable();
        validate(invocation, correlationId);
        if ((invocation.operation() == Operation.CLOSURE) != (closureHash != null)) {
            throw new InventoryException(400, "VALIDATION_ERROR", "Closure binding is required");
        }
        var body = JSON.createObjectNode()
                .put("invocationId", invocation.invocationId().toString())
                .put("orderId", invocation.orderId())
                .put("intentId", invocation.intentId().toString())
                .put("operation", invocation.operation().name())
                .put("commandId", invocation.commandId().toString())
                .put("targetTransactionId", invocation.targetTransactionId())
                .putNull("attemptId")
                .put("payloadHash", invocation.payloadHash())
                .put("claimToken", invocation.claimToken().toString())
                .put("generation", invocation.generation())
                .put("destinationService", "inventory-service");
        var builder = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-Correlation-Id", correlationId)
                .header("X-Command-Id", invocation.commandId().toString())
                .header("Idempotency-Key", "gate:" + invocation.intentId() + ":" + invocation.targetTransactionId() + ":v1")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (closureHash != null) {
            builder.header("X-Closure-Intent-Id", invocation.intentId().toString())
                    .header("X-Closure-Command-Id", invocation.commandId().toString())
                    .header("X-Closure-Request-Hash", closureHash);
        }
        var request = builder.build();
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            // Waiting for the completed body also bounds a peer that stalls after sending headers.
            var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                throw unavailable();
            }
            return verifyResponse(response.body(), invocation);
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
                || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("Order Gate origin must be an HTTPS origin");
        }
        return uri.resolve(PATH);
    }

    private static void validate(Invocation i, String correlationId) {
        if (i == null || i.invocationId() == null || i.intentId() == null || i.commandId() == null
                || i.claimToken() == null || i.operation() == null || i.generation() < 1
                || i.orderId() == null || !IDENTIFIER.matcher(i.orderId()).matches()
                || i.targetTransactionId() == null || !IDENTIFIER.matcher(i.targetTransactionId()).matches()
                || i.payloadHash() == null || !HASH.matcher(i.payloadHash()).matches()
                || correlationId == null || correlationId.isBlank() || !correlationId.equals(correlationId.strip())
                || !correlationId.matches("[ -~]{1,128}")) {
            throw new InventoryException(400, "VALIDATION_ERROR", "Invalid Inventory Gate invocation");
        }
    }

    private static AcceptedDecision verifyResponse(byte[] wire, Invocation invocation) {
        try {
            var body = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(wire)).toString());
            if (body == null || !body.isObject() || body.size() != RESPONSE_FIELDS.size()
                    || RESPONSE_FIELDS.stream().anyMatch(field -> !body.has(field))) {
                throw unavailable();
            }
            var generation = body.path("generation");
            String decidedAt = body.path("decidedAt").textValue();
            if (!invocation.invocationId().toString().equals(body.path("invocationId").textValue())
                    || !canonicalUuid(body.path("decisionId"))
                    || !generation.isIntegralNumber() || !generation.canConvertToLong()
                    || generation.longValue() != invocation.generation()
                    || decidedAt == null || !decidedAt.endsWith("Z")) {
                throw unavailable();
            }
            Instant decisionTime = Instant.parse(decidedAt);
            var reason = body.path("reasonCode");
            String decision = body.path("decision").textValue();
            if ("ACCEPTED".equals(decision) && reason.isNull()) {
                return new AcceptedDecision(invocation.invocationId(), invocation.targetTransactionId(),
                        UUID.fromString(body.required("decisionId").textValue()), decisionTime, invocation.generation());
            }
            if ("DENIED".equals(decision) && reason.isTextual() && IDENTIFIER.matcher(reason.textValue()).matches()) {
                throw new InventoryException(409, "GATE_DENIED", "Order Gate denied the Inventory invocation");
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

    private static InventoryException unavailable() {
        return new InventoryException(503, "SERVICE_UNAVAILABLE", "Order Gate could not authorize this Inventory transaction");
    }
}
