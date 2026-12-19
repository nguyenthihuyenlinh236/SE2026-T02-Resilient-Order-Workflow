package com.example.orderworkflow.inventory;

import com.example.orderworkflow.inventory.repository.InventoryClosures.Observation;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeMap;

/** API14 §13.4 fixture projection only. No allocation, persistence, HTTP or delivery. */
record InventoryClosureProjection(CommandIdentity original, String evidenceId, BigInteger version, Instant observedAt) {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private String resource() {
        return "CANCEL".equals(original.operation()) ? original.orderId() : original.reservationId();
    }

    private ObjectNode envelope(String status, String reason) throws Exception {
        var fields = new TreeMap<String, Object>();
        fields.put("sourceService", "inventory-service");
        fields.put("orderId", original.orderId());
        fields.put("intentId", original.intentId());
        fields.put("operation", original.operation());
        fields.put("commandId", original.commandId());
        fields.put("attemptId", null);
        fields.put("resourceId", resource());
        fields.put("status", status);
        fields.put("reasonCode", reason);
        fields.put("amount", null);
        fields.put("currency", null);
        fields.put("resourceVersion", version);
        fields.put("observedAt", observedAt.toString());
        fields.put("commandPayloadHash", original.hash());
        fields.put("evidenceId", evidenceId);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(fields));
        fields.put("evidenceHash", HexFormat.of().formatHex(digest));
        ObjectNode proof = JSON.valueToTree(fields);
        return proof.put("commandKey", original.key());
    }

    ObjectNode closure(Observation saved) throws Exception {
        var snapshot = saved.snapshot();
        var closure = saved.closure();
        var fence = saved.tombstone();
        String key = "closure:inventory-service:" + original.operation() + ":" + original.commandId()
                + ":" + resource() + ":v1";
        if (!Set.of("RESERVE", "COMMIT", "CANCEL").contains(original.operation())
                || !original.operation().equals(saved.operation()) || !resource().equals(saved.resourceId())
                || !original.intentId().equals(saved.intentId()) || !original.commandId().equals(saved.commandId())
                || !original.hash().equals(saved.commandPayloadHash()) || !key.equals(closure.closureKey())
                || !snapshot.closureId().equals(closure.closureId())
                || !java.util.Objects.equals(snapshot.closedAt(), closure.closedAt())
                || !java.util.Objects.equals(snapshot.effectId(), closure.effectId())) {
            throw new IllegalArgumentException("Original identity or Closure mismatch");
        }
        boolean valid = switch (snapshot.status()) {
            case "NO_EFFECT" -> snapshot.closedAt() != null && snapshot.effectId() == null && fence != null
                    && fence.closedGeneration() == closure.generation() && fence.attemptId() == null
                    && original.intentId().equals(fence.intentId()) && original.commandId().equals(fence.commandId())
                    && original.hash().equals(fence.commandPayloadHash()) && resource().equals(fence.resourceId());
            case "EFFECT_FOUND" -> snapshot.closedAt() != null && snapshot.effectId() != null && fence == null;
            case "EFFECT_UNRESOLVED" -> snapshot.closedAt() == null && snapshot.effectId() == null && fence == null;
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("Invalid Closure disposition");
        var proof = envelope(snapshot.status(), snapshot.reasonCode()).putNull("result");
        proof.set("closure", JSON.valueToTree(closure));
        proof.set("tombstone", JSON.valueToTree(fence));
        return proof;
    }

    ObjectNode normal(ObjectNode journal) throws Exception {
        var result = JSON.createObjectNode();
        String status = journal.required("status").asText();
        String reason = null;
        switch (original.operation()) {
            case "RESERVE" -> {
                reason = journal.required("reasonCode").textValue();
                result.set("reasonCode", journal.get("reasonCode"));
                result.set("reservedAt", journal.required("reservedAt"));
                result.set("reservationId", journal.required("reservationId"));
                result.put("orderId", original.orderId()).put("status", status);
            }
            case "COMMIT" -> result.set("commitId", journal.required("commitId"));
            case "RELEASE" -> result.put("reservationId", resource()).put("orderId", original.orderId())
                    .put("status", status).set("releasedAt", journal.required("releasedAt"));
            case "UNDO_COMMIT" -> {
                result.set("commitId", journal.required("commitId"));
                result.set("undoId", journal.required("undoId"));
            }
            case "CANCEL" -> result.set("reservationStatus", journal.required("reservationStatus"));
            default -> throw new IllegalArgumentException("Unsupported Inventory operation");
        }
        var proof = envelope(status, reason).putNull("closure").putNull("tombstone");
        proof.set("result", result);
        return proof;
    }
}
