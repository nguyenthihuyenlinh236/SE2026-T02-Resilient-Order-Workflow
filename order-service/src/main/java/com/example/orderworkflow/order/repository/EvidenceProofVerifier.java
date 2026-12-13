package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.repository.OrderEvidenceIntake.Facts;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake.JournalSnapshot;
import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class EvidenceProofVerifier {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern KEY = Pattern.compile("[!-~]{1,512}");
    private static final Map<String, List<String>> RESULT_FIELDS = Map.of(
            "CAPTURE", List.of("paymentId", "debitEvidence", "retryable"),
            "REFUND", List.of("refundId", "paymentId"),
            "RESERVE", List.of("reservationId", "orderId", "status", "reservedAt", "reasonCode"),
            "RELEASE", List.of("reservationId", "orderId", "status", "releasedAt"),
            "COMMIT", List.of("commitId"),
            "UNDO_COMMIT", List.of("commitId", "undoId"),
            "CANCEL", List.of("reservationStatus"));

    private EvidenceProofVerifier() { }

    static JournalSnapshot verify(ObjectMapper json, Facts facts, ObjectNode expected, byte[] wire) {
        try {
            var proof = CanonicalJson.object(json, wire);
            var projection = proof.deepCopy();
            projection.remove(List.of("commandKey", "result", "closure", "tombstone"));
            if (proof.size() != 20 || proof.get("result") == null || !(proof.get("result") instanceof ObjectNode result)
                    || !proof.path("closure").isNull() || !proof.path("tombstone").isNull()
                    || !proof.path("commandKey").isTextual()
                    || !KEY.matcher(proof.path("commandKey").textValue()).matches()
                    || projection.size() != 16 || !projection.path("evidenceHash").isTextual()) throw invalid();

            var preimage = projection.deepCopy();
            preimage.remove("evidenceHash");
            if (!CanonicalJson.sha256(preimage).equals(projection.path("evidenceHash").textValue())) {
                throw new OrderException(400, "INVALID_PAYLOAD_HASH", "Owner proof Evidence hash does not match");
            }
            if (!CanonicalJson.encode(expected).equals(CanonicalJson.encode(projection))) throw invalid();
            validateResult(facts, result);
            return new JournalSnapshot(facts, proof.path("commandKey").textValue(), result, null, null);
        } catch (IOException | IllegalArgumentException | DateTimeParseException malformed) {
            throw invalid();
        }
    }

    private static void validateResult(Facts facts, ObjectNode result) {
        var fields = RESULT_FIELDS.get(facts.operation());
        if (fields == null || result.size() != fields.size() || fields.stream().anyMatch(field -> !result.has(field))) {
            throw invalid();
        }
        switch (facts.operation()) {
            // The shared locked intake also validates debit/retryable and financial/Attempt binding.
            case "CAPTURE" -> requireIdentifier(result.get("paymentId"));
            case "REFUND" -> {
                requireIdentifier(result.get("refundId"));
                requireIdentifier(result.get("paymentId"));
            }
            case "COMMIT" -> requireIdentifier(result.get("commitId"));
            case "UNDO_COMMIT" -> {
                requireIdentifier(result.get("commitId"));
                requireIdentifier(result.get("undoId"));
            }
            case "CANCEL" -> {
                var status = result.get("reservationStatus");
                if (!status.isTextual() || !Set.of("RELEASED", "REJECTED", "NOT_CREATED").contains(status.textValue())) {
                    throw invalid();
                }
            }
            case "RESERVE", "RELEASE" -> validateInventorySnapshot(facts, result);
            default -> throw invalid();
        }
    }

    private static void validateInventorySnapshot(Facts facts, ObjectNode result) {
        if (!facts.orderId().equals(result.get("orderId").textValue())
                || !facts.status().equals(result.get("status").textValue())) throw invalid();
        if ("REJECTED".equals(facts.status())) {
            if (!result.get("reservationId").isNull() || !result.get("reservedAt").isNull()
                    || facts.reasonCode() == null || !facts.reasonCode().equals(result.get("reasonCode").textValue())) {
                throw invalid();
            }
            return;
        }
        if (!facts.resourceId().equals(result.get("reservationId").textValue())) throw invalid();
        if ("RESERVE".equals(facts.operation()) && (!result.get("reasonCode").isNull() || facts.reasonCode() != null)) {
            throw invalid();
        }
        var time = result.get("RESERVE".equals(facts.operation()) ? "reservedAt" : "releasedAt");
        if (!time.isTextual() || !time.textValue().endsWith("Z")) throw invalid();
        Instant.parse(time.textValue());
    }

    private static void requireIdentifier(JsonNode value) {
        if (!value.isTextual() || !IDENTIFIER.matcher(value.textValue()).matches()) throw invalid();
    }

    private static OrderException invalid() {
        return new OrderException(400, "VALIDATION_ERROR", "Owner proof does not match the Evidence contract");
    }
}
