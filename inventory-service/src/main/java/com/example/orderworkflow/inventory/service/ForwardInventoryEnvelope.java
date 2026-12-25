package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.api.InventoryTracing;
import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

public final class ForwardInventoryEnvelope {
    private static final ObjectMapper WIRE_JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern UUID_FORMAT = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Set<String> COMMON = Set.of("orderId", "reservationId", "commandId", "correlationId",
            "intentId", "claimToken", "generation", "payloadHash");

    private ForwardInventoryEnvelope() {}

    public record Fence(String correlationId, UUID claimToken, long generation) {}
    public record Reserve(CommandIdentity identity, String legacyHash, ReserveRequest request, Fence fence) {}
    public record Commit(CommandIdentity identity, String commitId, Fence fence) {}
    public record Release(CommandIdentity identity, Fence fence) {}

    public static Reserve validateReserve(byte[] body, String command, String correlation, String key) {
        var request = parse(body, Set.of("storeId", "items"));
        var preimage = common(request, command, correlation, "RESERVE");
        if (!("reserve:" + preimage.get("orderId") + ":v1").equals(key)) {
            throw invalid("Idempotency-Key does not match Reserve identity");
        }
        preimage.put("storeId", text(request, "storeId", 100));
        var items = request.path("items");
        if (!items.isArray() || items.isEmpty() || items.size() > 100) {
            throw invalid("items must contain 1 to 100 entries");
        }
        var input = new ArrayList<Item>();
        for (var item : items) {
            var quantity = item.path("quantity");
            if (!item.isObject() || item.size() != 2 || !quantity.isIntegralNumber()
                    || !quantity.canConvertToInt() || quantity.intValue() < 1) {
                throw invalid("Each item must contain sku and a positive integer quantity");
            }
            input.add(new Item(text(item, "sku", 128), quantity.intValue()));
        }
        var normalized = InventoryService.normalize(input);
        preimage.put("items", normalized.stream()
                .map(item -> new TreeMap<>(Map.of("quantity", item.quantity(), "sku", item.sku()))).toList());
        var identity = identity(request, preimage, key);
        var legacy = new ReserveRequest(identity.orderId(), identity.reservationId(), (String) preimage.get("storeId"),
                normalized);
        return new Reserve(identity, InventoryService.hash(legacy, normalized), legacy, fence(request, correlation));
    }

    public static Commit validateCommit(byte[] body, String command, String correlation, String key,
            String reservationId) {
        var request = parse(body, Set.of("commitId"));
        var preimage = common(request, command, correlation, "COMMIT");
        Identifiers.require(reservationId, "reservationId");
        if (!reservationId.equals(preimage.get("reservationId"))) {
            throw invalid("reservationId must match the path");
        }
        if (!("inventory:commit:" + preimage.get("orderId") + ":" + reservationId + ":v1").equals(key)) {
            throw invalid("Idempotency-Key does not match Commit identity");
        }
        String commitId = identifier(request, "commitId");
        preimage.put("commitId", commitId);
        return new Commit(identity(request, preimage, key), commitId, fence(request, correlation));
    }

    public static Release validateRelease(byte[] body, String command,
            String correlation, String key, String reservationId) {
        Identifiers.require(reservationId, "reservationId");

        // RELEASE takes reservationId exclusively from the path.
        var request = parseRelease(body);
        request.put("reservationId", reservationId);
        var preimage = common(request, command, correlation, "RELEASE");

        String orderId = (String) preimage.get("orderId");
        String intentId = (String) preimage.get("intentId");

        if (!("inventory:release:" + orderId + ":" + reservationId + ":v1").equals(key)) {
            throw invalid("Idempotency-Key does not match Release identity");
        }

        String hash;
        try {
            String canonical = WIRE_JSON.writer()
                    .without(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .writeValueAsString(java.util.List.of(
                            "RELEASE", orderId, reservationId, intentId, command));
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash Release command", e);
        }

        if (!hash.equals(request.path("payloadHash").textValue())) {
            throw new InventoryException(400, "INVALID_PAYLOAD_HASH",
                    "Payload hash does not match the canonical Release command");
        }

        var identity = new CommandIdentity("RELEASE", orderId, reservationId,
                command, intentId, key, hash, "canonical-v1");
        return new Release(identity, fence(request, correlation));
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode parseRelease(byte[] body) {
        try {
            var request = WIRE_JSON.readTree(StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(body)).toString());
            var expected = new HashSet<>(COMMON);
            expected.remove("reservationId");

            if (request == null || !request.isObject()
                    || request.size() != expected.size()
                    || expected.stream().anyMatch(field -> !request.hasNonNull(field))) {
                throw invalid("Missing or unexpected Release command fields");
            }

            return (com.fasterxml.jackson.databind.node.ObjectNode) request;
        } catch (IOException e) {
            throw invalid("Invalid UTF-8 JSON command");
        }
    }

    private static Fence fence(JsonNode request, String correlation) {
        return new Fence(correlation, UUID.fromString(request.path("claimToken").textValue()),
                request.path("generation").longValue());
    }

    private static JsonNode parse(byte[] body, Set<String> fields) {
        try {
            var request = WIRE_JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
            var expected = new HashSet<>(COMMON);
            expected.addAll(fields);
            if (request == null || !request.isObject() || request.size() != expected.size()
                    || expected.stream().anyMatch(field -> !request.hasNonNull(field))) {
                throw invalid("Missing or unexpected command fields");
            }
            return request;
        } catch (IOException e) {
            throw invalid("Invalid UTF-8 JSON command");
        }
    }

    public record Cancel(CommandIdentity identity, String reason, Fence fence) {}

    public static JsonNode cancelBody(byte[] body) {
        try {
            var node = WIRE_JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
            if (node == null || !node.isObject()) throw invalid("Expected Cancel object");
            return node;
        } catch (IOException e) {
            throw invalid("Malformed Cancel command");
        }
    }

    public static Cancel validateCancel(JsonNode request, String command, String correlation, String key, String path) {
        if (request.size() != 8 || request.has("reservationId")) throw invalid("Invalid Cancel fields");
        String intent = validateFence(request, command, correlation);
        String order = identifier(request, "orderId");
        String reason = text(request, "reason", 255);
        if (!order.equals(path) || !("inventory:cancel:" + order + ":v1").equals(key)) {
            throw invalid("Cancel path or key mismatch");
        }
        try {
            byte[] bytes = WIRE_JSON.writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .writeValueAsString(java.util.List.of("CANCEL", order, reason, intent, command))
                    .getBytes(StandardCharsets.UTF_8);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!hash.equals(request.path("payloadHash").textValue())) {
                throw new InventoryException(400, "INVALID_PAYLOAD_HASH", "Invalid Cancel hash");
            }
            return new Cancel(new CommandIdentity("CANCEL", order, null, command, intent, key, hash, "canonical-v1"),
                    reason, fence(request, correlation));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash Cancel command", e);
        }
    }

    private static TreeMap<String, Object> common(JsonNode request, String command, String correlation, String operation) {
        String intent = validateFence(request, command, correlation);
        return new TreeMap<>(Map.of("operation", operation, "orderId", identifier(request, "orderId"),
                "reservationId", identifier(request, "reservationId"), "intentId", intent));
    }

    private static String validateFence(JsonNode request, String command, String correlation) {
        String commandId = text(request, "commandId", 128);
        String correlationId = text(request, "correlationId", 128);
        if (!commandId.equals(command) || !correlationId.equals(correlation)) {
            throw new InventoryException(400, "HEADER_BODY_MISMATCH", "Command and correlation headers must match the body");
        }
        if (!InventoryTracing.validHeader(correlationId) || !correlationId.equals(correlationId.strip())) {
            throw invalid("correlationId must contain printable ASCII without surrounding whitespace");
        }
        String intent = text(request, "intentId", 128);
        if (!UUID_FORMAT.matcher(commandId).matches() || !UUID_FORMAT.matcher(intent).matches()
                || !UUID_FORMAT.matcher(text(request, "claimToken", 128)).matches()) {
            throw invalid("commandId, intentId and claimToken must be canonical UUIDs");
        }
        var generation = request.path("generation");
        if (!generation.isIntegralNumber() || !generation.canConvertToLong() || generation.longValue() < 1) {
            throw invalid("generation must be a positive integer");
        }
        return intent;
    }

    private static String identifier(JsonNode request, String field) {
        String value = text(request, field, 128);
        Identifiers.require(value, field);
        return value;
    }

    private static String text(JsonNode request, String field, int maximum) {
        var node = request.path(field);
        String value = node.textValue();
        if (value == null || value.isBlank() || value.length() > maximum
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw invalid("Invalid " + field);
        }
        return value;
    }

    private static CommandIdentity identity(JsonNode request, Map<String, Object> preimage, String key) {
        String hash;
        try {
            String canonical = WIRE_JSON.writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .writeValueAsString(preimage);
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash Inventory command", e);
        }
        if (!hash.equals(request.path("payloadHash").textValue())) {
            throw new InventoryException(400, "INVALID_PAYLOAD_HASH", "Payload hash does not match the canonical command");
        }
        return new CommandIdentity((String) preimage.get("operation"), (String) preimage.get("orderId"),
                (String) preimage.get("reservationId"), request.path("commandId").textValue(),
                (String) preimage.get("intentId"), key, hash, "canonical-v1");
    }

    private static InventoryException invalid(String message) {
        return new InventoryException(400, "VALIDATION_ERROR", message);
    }
}
