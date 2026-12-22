package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Syntactic binding only. The caller must authenticate Order and verify the original command independently. */
record InventoryClosureRequest(String closureId, String orderId, String operation, String resourceId,
        UUID originalIntent, UUID originalCommand, String originalHash, UUID closureIntent, UUID closureCommand,
        String requestHash, UUID claimToken, long generation, String correlationId) {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> FIELDS = Set.of("closureId", "orderId", "operation", "resourceId", "intentId",
            "commandId", "attemptId", "obligationId", "ownerPrincipalId", "payloadHash", "generation", "claimToken");

    static InventoryClosureRequest parse(HttpServletRequest request, byte[] wire) {
        UUID c = uuid(header(request, "X-Closure-Intent-Id"));
        UUID command = uuid(header(request, "X-Closure-Command-Id"));
        String requestHash = header(request, "X-Closure-Request-Hash");
        UUID commandHeader = uuid(header(request, "X-Command-Id"));
        String correlation = header(request, "X-Correlation-Id");
        if (!InventoryTracing.validHeader(correlation)) throw invalid();
        try {
            var body = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(wire)).toString());
            if (body == null || !body.isObject() || body.size() != FIELDS.size()
                    || !FIELDS.stream().allMatch(body::has)) throw invalid();
            String operation = body.path("operation").asText("");
            String order = identifier(body, "orderId");
            String resource = identifier(body, "resourceId");
            String closure = identifier(body, "closureId");
            if (!Set.of("RESERVE", "COMMIT", "CANCEL").contains(operation)
                    || ("CANCEL".equals(operation) && !order.equals(resource))
                    || !body.get("attemptId").isNull() || !body.get("obligationId").isNull()
                    || !body.get("ownerPrincipalId").isNull()) throw invalid();
            UUID o = uuid(body.get("intentId").textValue());
            UUID originalCommand = uuid(body.get("commandId").textValue());
            if (c.equals(o) || command.equals(originalCommand)) throw invalid();
            String key = "closure:inventory-service:" + operation + ":" + originalCommand + ":" + resource + ":v1";
            if (!key.equals(header(request, "Idempotency-Key"))) throw invalid();
            UUID token = uuid(body.get("claimToken").textValue());
            var g = body.get("generation");
            if (!g.isIntegralNumber() || !g.canConvertToLong() || g.longValue() <= 0) throw invalid();
            if (!originalCommand.equals(commandHeader)) {
                throw new InventoryException(400, "HEADER_BODY_MISMATCH", "Original command header mismatch");
            }
            String k = hash(requestHash);
            String h = hash(body.get("payloadHash").textValue());
            var stable = new TreeMap<String, JsonNode>();
            body.fields().forEachRemaining(entry -> stable.put(entry.getKey(), entry.getValue()));
            stable.remove("generation");
            stable.remove("claimToken");
            String computed = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(stable)));
            if (!k.equals(computed)) throw invalidHash();
            return new InventoryClosureRequest(closure, order, operation, resource, o, originalCommand, h,
                    c, command, k, token, g.longValue(), correlation);
        } catch (IOException e) {
            throw invalid();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding binding() {
        String originalKey = switch (operation) {
            case "RESERVE" -> "reserve:" + orderId + ":v1";
            case "COMMIT" -> "inventory:commit:" + orderId + ":" + resourceId + ":v1";
            case "CANCEL" -> "inventory:cancel:" + orderId + ":v1";
            default -> throw invalid();
        };

        String closureKey = "closure:inventory-service:" + operation
                + ":" + originalCommand + ":" + resourceId + ":v1";

        return new com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding(
                closureId, closureIntent, closureCommand,
                originalIntent, originalCommand, orderId, operation,
                resourceId, originalKey, closureKey, originalHash,
                requestHash, "canonical-v1");
    }

    private static String header(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) throw invalid();
        String value = values.nextElement();
        if (values.hasMoreElements() || value.isBlank() || value.contains(",")) throw invalid();
        return value;
    }

    private static UUID uuid(String value) {
        if (value == null) throw invalid();
        try {
            var id = UUID.fromString(value);
            if (!id.toString().equals(value)) throw invalid();
            return id;
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static String identifier(JsonNode body, String field) {
        String value = body.get(field).textValue();
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) throw invalid();
        return value;
    }

    private static String hash(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw invalidHash();
        return value;
    }

    private static InventoryException invalidHash() {
        return new InventoryException(400, "INVALID_PAYLOAD_HASH", "Invalid Closure hash");
    }

    private static InventoryException invalid() {
        return new InventoryException(400, "VALIDATION_ERROR", "Invalid Inventory Closure request");
    }
}
