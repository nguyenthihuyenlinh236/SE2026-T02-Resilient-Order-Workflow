package com.example.orderworkflow.order.api;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.OrderGateAuthority;
import com.example.orderworkflow.order.security.ServicePrincipal;
import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/saga/gate-invocations")
public class OrderGateController {
    private static final Set<String> FIELDS = Set.of("invocationId", "orderId", "intentId", "operation",
            "commandId", "targetTransactionId", "attemptId", "payloadHash", "claimToken", "generation",
            "destinationService");
    private static final Pattern PRINTABLE = Pattern.compile("[\\x21-\\x7E]{1,512}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> DESTINATIONS = Set.of("inventory-service", "payment-service");
    private static final Set<String> OPERATIONS = Set.of(
            "RESERVE", "CAPTURE", "COMMIT", "RELEASE", "CANCEL", "UNDO_COMMIT", "REFUND", "CLOSURE");
    private final OrderGateAuthority authority;
    private final ObjectMapper json;

    public OrderGateController(OrderGateAuthority authority, ObjectMapper json) {
        this.authority = authority;
        this.json = json;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public OrderGateAuthority.Decision decide(@AuthenticationPrincipal ServicePrincipal principal,
            @RequestHeader("X-Correlation-Id") String correlationId,
            @RequestHeader("X-Command-Id") String commandHeader,
            @RequestHeader("Idempotency-Key") List<String> keys,
            jakarta.servlet.http.HttpServletRequest http, @RequestBody byte[] wire) {
        if (keys.size() != 1) invalid();
        String key = keys.get(0);
        ObjectNode body = object(wire);
        boolean closure = "CLOSURE".equals(body.path("operation").textValue());
        String claimedDestination = body.path("destinationService").textValue();
        if (closure && claimedDestination != null && DESTINATIONS.contains(claimedDestination)
                && !principal.serviceId().equals(claimedDestination)) {
            throw new OrderException(403, "FORBIDDEN", "Gate caller does not match destination");
        }
        JsonNode commandNode = body.get("commandId");
        JsonNode correlationNode = body.get("correlationId");
        boolean tracingMismatch = commandNode == null || !commandNode.isTextual()
                || !commandHeader.equals(commandNode.textValue())
                || (correlationNode != null && (!correlationNode.isTextual()
                    || !correlationId.equals(correlationNode.textValue())));
        if (!closure && tracingMismatch) {
            throw new OrderException(400, "HEADER_BODY_MISMATCH", "Tracing headers do not match the body");
        }
        if (!FIELDS.equals(fieldNames(body))) invalid();
        String commandText = closure ? text(body, "commandId", false) : commandNode.textValue();
        if (!PRINTABLE.matcher(key).matches()) invalid();
        String orderId = text(body, "orderId", false);
        String operation = text(body, "operation", false);
        String target = text(body, "targetTransactionId", false);
        // API14 §13.4: for Closure, check the JSON type now and the hash format after identity.
        if (!body.path("payloadHash").isTextual()) invalid();
        String payloadHash = body.get("payloadHash").textValue();
        if (!closure && !HASH.matcher(payloadHash).matches()) invalidHash();
        String destination = text(body, "destinationService", false);
        UUID attemptId = nullableUuid(body, "attemptId");
        if (!IDENTIFIER.matcher(orderId).matches() || !IDENTIFIER.matcher(target).matches()
                || !OPERATIONS.contains(operation)
                || !DESTINATIONS.contains(destination)
                || (Set.of("CAPTURE", "REFUND").contains(operation) && attemptId == null)
                || (!Set.of("CAPTURE", "REFUND", "CLOSURE").contains(operation) && attemptId != null)) invalid();
        var invocation = new OrderGateAuthority.Invocation(
                uuid(body, "invocationId"), orderId, uuid(body, "intentId"), operation,
                canonicalUuid(commandText), target, attemptId, payloadHash, uuid(body, "claimToken"),
                positiveLong(body, "generation"), destination);
        String hash = null;
        if (closure) {
            canonicalUuid(commandHeader);
            UUID intent = canonicalUuid(single(http, "X-Closure-Intent-Id"));
            UUID command = canonicalUuid(single(http, "X-Closure-Command-Id"));
            hash = single(http, "X-Closure-Request-Hash");
            if (tracingMismatch || !intent.equals(invocation.intentId())
                    || !command.equals(invocation.commandId()))
                throw new OrderException(400, "HEADER_BODY_MISMATCH", "Closure identity mismatch");
            if (!HASH.matcher(payloadHash).matches()) invalidHash();
            if (!HASH.matcher(hash).matches())
                throw new OrderException(400, "INVALID_PAYLOAD_HASH", "Invalid Closure hash");
        } else if (http.getHeader("X-Closure-Intent-Id") != null || http.getHeader("X-Closure-Command-Id") != null
                || http.getHeader("X-Closure-Request-Hash") != null) invalid();
        if (hash == null) return authority.decide(principal.serviceId(), key, correlationId, invocation);
        return authority.decide(principal.serviceId(), key, correlationId, invocation, hash);
    }

    private static String single(jakarta.servlet.http.HttpServletRequest http, String name) {
        var values = java.util.Collections.list(http.getHeaders(name));
        if (values.size()!=1 || !PRINTABLE.matcher(values.get(0)).matches() || values.get(0).contains(",")) invalid();
        return values.get(0);
    }

    @GetMapping(value = "/{invocationId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public OrderGateAuthority.Decision query(@AuthenticationPrincipal ServicePrincipal principal,
            @PathVariable String invocationId) {
        UUID id;
        try { id = canonicalUuid(invocationId); }
        catch (RuntimeException invalid) {
            throw new OrderException(400, "VALIDATION_ERROR", "Invalid Gate invocation identity");
        }
        return authority.query(principal.serviceId(), id)
                .orElseThrow(() -> new OrderException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "Gate decision not found"));
    }

    private ObjectNode object(byte[] wire) {
        try { return CanonicalJson.object(json, wire); }
        catch (IOException | IllegalArgumentException invalid) {
            throw new OrderException(400, "VALIDATION_ERROR", "Invalid Gate request JSON");
        }
    }

    private static Set<String> fieldNames(ObjectNode body) {
        var names = new java.util.HashSet<String>();
        body.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String text(ObjectNode body, String name, boolean nullable) {
        JsonNode value = body.get(name);
        if (nullable && value != null && value.isNull()) return null;
        if (value == null || !value.isTextual() || value.textValue().isEmpty() || value.textValue().length() > 128) invalid();
        return value.textValue();
    }

    private static UUID uuid(ObjectNode body, String name) { return canonicalUuid(text(body, name, false)); }
    private static UUID nullableUuid(ObjectNode body, String name) {
        String value = text(body, name, true);
        return value == null ? null : canonicalUuid(value);
    }
    private static UUID canonicalUuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equals(value)) invalid();
            return parsed;
        } catch (IllegalArgumentException error) {
            invalid();
            throw error;
        }
    }
    private static long positiveLong(ObjectNode body, String name) {
        JsonNode value = body.get(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) invalid();
        return value.longValue();
    }
    private static void invalidHash() {
        throw new OrderException(400, "INVALID_PAYLOAD_HASH", "Gate payload hash is invalid");
    }
    private static void invalid() { throw new OrderException(400, "VALIDATION_ERROR", "Invalid Gate request"); }
}
