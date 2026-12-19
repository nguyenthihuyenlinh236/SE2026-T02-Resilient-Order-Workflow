package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.inventory.repository.InventoryClosures.Closure;
import com.example.orderworkflow.inventory.repository.InventoryClosures.Observation;
import com.example.orderworkflow.inventory.repository.InventoryClosures.Snapshot;
import com.example.orderworkflow.inventory.repository.InventoryClosures.Tombstone;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class InventoryClosureProjectionTests {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String H = "5c929de32c14f5f45d1442a8d53ab67b08021ec4f5cdb7b6eacb7768aa5ede8f";
    private static final String K = "b".repeat(64);
    private static final Instant AT = Instant.parse("2026-12-03T08:00:06Z");

    private CommandIdentity identity(String op) {
        String key = switch (op) {
            case "RESERVE" -> "reserve:ORD-001:v1";
            case "COMMIT" -> "inventory:commit:ORD-001:RSV-001:v1";
            case "RELEASE" -> "inventory:release:ORD-001:RSV-001:v1";
            case "CANCEL" -> "inventory:cancel:ORD-001:v1";
            case "UNDO_COMMIT" -> "inventory:undo-commit:ORD-001:RSV-001:COMMIT-001:v1";
            default -> throw new IllegalArgumentException(op);
        };
        return new CommandIdentity(op, "ORD-001", "CANCEL".equals(op) ? null : "RSV-001",
                "00000002-0000-4000-8000-000000000007", "00000001-0000-4000-8000-000000000007",
                key, H, "canonical-v1");
    }

    private void assertEnvelope(ObjectNode proof) {
        var envelope = proof.deepCopy();
        envelope.remove(List.of("result", "closure", "tombstone", "commandKey"));
        assertThat(envelope.properties()).extracting(java.util.Map.Entry::getKey).containsExactlyInAnyOrder(
                "evidenceId", "sourceService", "orderId", "intentId", "operation", "commandId", "attemptId",
                "resourceId", "status", "reasonCode", "amount", "currency", "resourceVersion", "observedAt",
                "commandPayloadHash", "evidenceHash");
        for (String field : List.of("attemptId", "amount", "currency")) {
            assertThat(envelope.required(field).isNull()).isTrue();
        }
        assertThat(envelope.path("commandPayloadHash").asText()).isEqualTo(H);
    }

    @Test
    void commitMatchesApi14EvidenceHash() throws Exception {
        var projection = new InventoryClosureProjection(identity("COMMIT"), "EVID-COMMIT-001", BigInteger.ONE, AT);
        var proof = projection.normal(JSON.createObjectNode().put("status", "COMMITTED").put("commitId", "COMMIT-001"));
        assertEnvelope(proof);
        assertThat(proof.get("evidenceHash").asText())
                .isEqualTo("b5940a5238e65802e61e5253b6b59aef3861eeb17c6a979238bfc39c01ff9869");
        assertThat(proof.get("result")).isEqualTo(JSON.createObjectNode().put("commitId", "COMMIT-001"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESERVE", "RELEASE", "UNDO_COMMIT", "CANCEL"})
    void normalResultHasOnlyContractFields(String op) throws Exception {
        var projection = new InventoryClosureProjection(identity(op), "OBS-1", BigInteger.ONE, AT);
        var result = JSON.createObjectNode();
        switch (op) {
            case "RESERVE" -> result.putNull("reservationId").put("orderId", "ORD-001").put("status", "REJECTED")
                    .putNull("reservedAt").put("reasonCode", "OUT_OF_STOCK");
            case "RELEASE" -> result.put("reservationId", "RSV-001").put("orderId", "ORD-001")
                    .put("status", "RELEASED").put("releasedAt", AT.toString());
            case "UNDO_COMMIT" -> result.put("commitId", "COMMIT-001").put("undoId", "UNDO-001");
            case "CANCEL" -> result.put("reservationStatus", "NOT_CREATED");
        }
        var journal = result.deepCopy();
        if ("CANCEL".equals(op)) journal.put("status", "CANCELLATION_RECORDED");
        if ("UNDO_COMMIT".equals(op)) journal.put("status", "RELEASED");
        var proof = projection.normal(journal);
        assertEnvelope(proof);
        assertThat(proof.get("result")).isEqualTo(result);
        assertThat(proof.get("resourceId").asText()).isEqualTo("CANCEL".equals(op) ? "ORD-001" : "RSV-001");
        assertThat(proof.get("closure").isNull() && proof.get("tombstone").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESERVE", "COMMIT", "CANCEL"})
    void suppliedVersionsKeepOriginalIdentityAndRequireAnIndependentFence(String op) throws Exception {
        var id = identity(op);
        String resource = "CANCEL".equals(op) ? id.orderId() : id.reservationId();
        String key = "closure:inventory-service:" + op + ":" + id.commandId() + ":" + resource + ":v1";
        var v1 = new InventoryClosureProjection(id, "OBS-1", BigInteger.ONE, AT);
        var v2 = new InventoryClosureProjection(id, "OBS-2", BigInteger.TWO, AT.plusSeconds(1));
        var unresolved = new Observation(op, id.intentId(), id.commandId(), resource, H,
                new Snapshot("C1", "EFFECT_UNRESOLVED", null, null, null),
                new Closure("C1", key, K, 3, null, null), null);
        var first = v1.closure(unresolved);
        assertEnvelope(first);
        assertThat(first.at("/closure/closedAt").isNull()).isTrue();
        assertThat(first.get("tombstone").isNull()).isTrue();
        var snapshot = new Snapshot("C1", "NO_EFFECT", null, null, AT);
        var closure = new Closure("C1", key, K, 4, AT, null);
        var fence = new Tombstone(id.intentId(), id.commandId(), null, resource, H, 4);
        var closed = new Observation(op, id.intentId(), id.commandId(), resource, H, snapshot, closure, fence);
        var second = v2.closure(closed);
        assertEnvelope(second);
        assertThat(second.get("result").isNull()).isTrue();
        assertThat(second.get("commandKey").asText()).isEqualTo(id.key()).isNotEqualTo(key);
        assertThat(second.at("/closure/closureRequestHash").asText()).isEqualTo(K);
        assertThat(second.at("/tombstone/commandPayloadHash").asText()).isEqualTo(H);
        assertThat(second.at("/tombstone/closedGeneration")).isEqualTo(second.at("/closure/generation"));
        assertThat(second.get("closure").size()).isEqualTo(6);
        assertThat(second.get("tombstone").size()).isEqualTo(6);
        assertThat(second.get("resourceVersion").intValue()).isEqualTo(2);
        assertThat(v1.closure(unresolved)).isEqualTo(first);
        assertThat(v2.closure(closed)).isEqualTo(second);
        assertThatThrownBy(() -> v2.closure(new Observation(op, id.intentId(), id.commandId(), resource, H,
                snapshot, closure, null))).isInstanceOf(IllegalArgumentException.class);
        var found = new Observation(op, id.intentId(), id.commandId(), resource, H,
                new Snapshot("C1", "EFFECT_FOUND", "EFF-1", null, AT),
                new Closure("C1", key, K, 4, AT, "EFF-1"), null);
        assertThat(v2.closure(found).get("tombstone").isNull()).isTrue();
    }
}
