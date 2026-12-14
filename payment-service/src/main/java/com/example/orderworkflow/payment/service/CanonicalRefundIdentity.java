package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.api.PaymentDtos.IDENTIFIER_PATTERN;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Business identity built from a validated Refund envelope and decoded payment path ID. */
public record CanonicalRefundIdentity(String orderId, String paymentId, Reason reason, UUID intentId, UUID commandId) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern IDENTIFIER = Pattern.compile(IDENTIFIER_PATTERN);

    public enum Reason { ORDER_FAILED, ORDER_EXPIRED, LATE_CAPTURE }

    public CanonicalRefundIdentity {
        if (orderId == null || paymentId == null || !IDENTIFIER.matcher(orderId).matches()
                || !IDENTIFIER.matcher(paymentId).matches() || reason == null || intentId == null
                || commandId == null) {
            throw new PaymentException(400, "VALIDATION_ERROR", "Invalid Refund identity");
        }
    }

    public String idempotencyKey() {
        return "payment:refund:" + orderId + ":" + paymentId + ":v1";
    }

    public String payloadHash() {
        var preimage = new TreeMap<>(Map.of("operation", "REFUND", "orderId", orderId,
                "paymentId", paymentId, "reason", reason.name(), "intentId", intentId.toString(),
                "commandId", commandId.toString()));
        try {
            byte[] canonical = JSON.writeValueAsBytes(preimage);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash canonical Refund", e);
        }
    }
}
