package com.example.orderworkflow.payment.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Strict Refund wire validation before owner lookup or Gate invocation. */
public record CanonicalRefundCommand(
        CanonicalRefundIdentity identity,
        String correlationId,
        UUID claimToken,
        long generation) {

    private static final Set<String> FIELDS = Set.of(
            "commandId", "orderId", "reason", "correlationId",
            "intentId", "claimToken", "generation", "payloadHash");

    private static final Pattern TRACING =
            Pattern.compile("[!-~]{1,128}");

    private static final Pattern HASH =
            Pattern.compile("[0-9a-f]{64}");

    public static CanonicalRefundCommand parse(
            String paymentId, byte[] wire,
            String commandHeader, String correlationHeader,
            String idempotencyKey) {

        var body = CanonicalCaptureCommand.readObject(wire);

        if (body.size() != FIELDS.size()
                || FIELDS.stream().anyMatch(field -> !body.has(field))) {
            throw invalid("Missing or unexpected Refund fields");
        }

        String command = text(body, "commandId");
        String correlation = text(body, "correlationId");

        if (commandHeader == null || correlationHeader == null
                || idempotencyKey == null) {
            throw invalid("Refund tracing and idempotency headers are required");
        }

        if (!command.equals(commandHeader)
                || !correlation.equals(correlationHeader)) {
            throw new PaymentException(400, "HEADER_BODY_MISMATCH",
                    "Refund tracing headers must match the body");
        }

        if (!TRACING.matcher(correlation).matches()) {
            throw invalid("Invalid correlationId");
        }

        UUID commandId = uuid(command, "commandId");
        UUID intentId = uuid(text(body, "intentId"), "intentId");
        UUID claimToken = uuid(text(body, "claimToken"), "claimToken");

        var generation = body.path("generation");

        if (!generation.isIntegralNumber()
                || !generation.canConvertToLong()
                || generation.longValue() < 1) {
            throw invalid("generation must be a positive integer");
        }

        CanonicalRefundIdentity.Reason reason;

        try {
            reason = CanonicalRefundIdentity.Reason.valueOf(
                    text(body, "reason"));
        } catch (IllegalArgumentException e) {
            throw invalid("Invalid Refund reason");
        }

        var identity = new CanonicalRefundIdentity(
                text(body, "orderId"), paymentId,
                reason, intentId, commandId);

        if (!identity.idempotencyKey().equals(idempotencyKey)) {
            throw invalid("Idempotency-Key does not match the Refund identity");
        }

        String hash = body.path("payloadHash").textValue();

        if (hash == null || !HASH.matcher(hash).matches()
                || !identity.payloadHash().equals(hash)) {
            throw new PaymentException(400, "INVALID_PAYLOAD_HASH",
                    "Payload hash does not match the canonical Refund");
        }

        return new CanonicalRefundCommand(
                identity, correlation, claimToken,
                generation.longValue());
    }

    private static String text(JsonNode body, String field) {
        String value = body.path(field).textValue();
        if (value == null) {
            throw invalid(field + " must be a string");
        }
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
