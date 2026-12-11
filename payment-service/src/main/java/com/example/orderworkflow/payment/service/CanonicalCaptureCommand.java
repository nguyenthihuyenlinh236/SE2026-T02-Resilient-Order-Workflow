package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.api.PaymentDtos.IDENTIFIER_PATTERN;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Wire validation for canonical Capture before authority or journal lookup. */
public record CanonicalCaptureCommand(UUID commandId, String correlationId, UUID intentId, UUID claimToken,
        long generation, String payloadHash, String orderId, UUID obligationId, UUID attemptId,
        String ownerPrincipalId, String amount, String currency, String idempotencyKey) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> FIELDS = Set.of("commandId", "correlationId", "intentId", "claimToken",
            "generation", "payloadHash", "orderId", "obligationId", "attemptId", "ownerPrincipalId", "amount", "currency");
    private static final Pattern AMOUNT = Pattern.compile("(?:0|[1-9][0-9]{0,11})(?:\\.[0-9]{1,2})?");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern IDENTIFIER = Pattern.compile(IDENTIFIER_PATTERN);
    private static final Pattern TRACING = Pattern.compile("[!-~]{1,128}");

    public static CanonicalCaptureCommand parse(byte[] wire, String commandHeader, String correlationHeader,
            String idempotencyKey) {
        return parse(readObject(wire), commandHeader, correlationHeader, idempotencyKey);
    }

    public static CanonicalCaptureCommand parse(JsonNode body, String commandHeader, String correlationHeader,
            String idempotencyKey) {
        if (!body.isObject() || body.size() != FIELDS.size()
                || FIELDS.stream().anyMatch(field -> !body.has(field))) {
            throw invalid("Missing or unexpected Capture fields");
        }
        String command = text(body, "commandId");
        String correlation = text(body, "correlationId");
        if (commandHeader == null || correlationHeader == null || idempotencyKey == null) {
            throw invalid("Capture tracing and idempotency headers are required");
        }
        if (!command.equals(commandHeader) || !correlation.equals(correlationHeader)) {
            throw new PaymentException(400, "HEADER_BODY_MISMATCH", "Capture tracing headers must match the body");
        }
        UUID commandId = uuid(command, "commandId");
        if (!TRACING.matcher(correlation).matches()) {
            throw invalid("Invalid correlationId");
        }
        UUID obligation = uuid(text(body, "obligationId"), "obligationId");
        UUID attempt = uuid(text(body, "attemptId"), "attemptId");
        UUID intent = uuid(text(body, "intentId"), "intentId");
        UUID token = uuid(text(body, "claimToken"), "claimToken");
        String expectedKey = "payment:capture:" + obligation + ":" + attempt + ":v1";
        if (!expectedKey.equals(idempotencyKey)) {
            throw invalid("Idempotency-Key does not match the Capture identity");
        }
        var generation = body.path("generation");
        if (!generation.isIntegralNumber() || !generation.canConvertToLong() || generation.longValue() < 1) {
            throw invalid("generation must be a positive integer");
        }
        String hash = body.path("payloadHash").textValue();
        if (hash == null || !HASH.matcher(hash).matches()) {
            throw new PaymentException(400, "INVALID_PAYLOAD_HASH", "Invalid Capture payload hash format");
        }
        String amount = text(body, "amount");
        if (!AMOUNT.matcher(amount).matches() || new BigDecimal(amount).signum() <= 0) {
            throw invalid("amount must be a positive decimal string");
        }
        String currency = text(body, "currency");
        if (!"VND".equals(currency)) {
            throw invalid("currency must be VND");
        }
        var capture = new CanonicalCaptureCommand(commandId, correlation, intent, token, generation.longValue(), hash,
                identifier(body, "orderId"), obligation, attempt, identifier(body, "ownerPrincipalId"),
                amount, currency, expectedKey);
        if (!capture.canonicalHash().equals(hash)) {
            throw new PaymentException(400, "INVALID_PAYLOAD_HASH", "Payload hash does not match the canonical Capture");
        }
        return capture;
    }

    private String canonicalHash() {
        var preimage = new TreeMap<>(Map.of(
                "operation", "CAPTURE", "orderId", orderId, "obligationId", obligationId.toString(),
                "attemptId", attemptId.toString(), "ownerPrincipalId", ownerPrincipalId,
                "amount", amount, "currency", currency, "intentId", intentId.toString(),
                "commandId", commandId.toString()));
        try {
            byte[] canonical = JSON.writeValueAsBytes(preimage);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash canonical Capture", e);
        }
    }

    public static JsonNode readObject(byte[] wire) {
        if (wire == null) throw invalid("Capture body is required");
        try {
            var body = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(wire)).toString());
            if (body == null || !body.isObject()) {
                throw invalid("Capture body must be a JSON object");
            }
            return body;
        } catch (IOException e) {
            throw invalid("Invalid UTF-8 JSON Capture body");
        }
    }

    private static String identifier(JsonNode body, String field) {
        String value = text(body, field);
        if (!IDENTIFIER.matcher(value).matches()) throw invalid("Invalid " + field);
        return value;
    }

    private static String text(JsonNode body, String field) {
        String value = body.path(field).textValue();
        if (value == null) throw invalid(field + " must be a string");
        return value;
    }

    private static UUID uuid(String value, String field) {
        try {
            UUID result = UUID.fromString(value);
            if (result.toString().equals(value)) return result;
        } catch (IllegalArgumentException e) {
            throw invalid(field + " must be a canonical UUID");
        }
        throw invalid(field + " must be a canonical UUID");
    }

    private static PaymentException invalid(String message) {
        return new PaymentException(400, "VALIDATION_ERROR", message);
    }
}
