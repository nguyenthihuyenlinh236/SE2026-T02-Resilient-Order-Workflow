package com.example.orderworkflow.order.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Offline API14 vectors for both owners. No endpoint, admission or live Gate is exercised here. */
class ClosureTransportContractTests {
    private final ObjectMapper json = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {"RESERVE", "COMMIT", "CANCEL", "CAPTURE"})
    void stableClosureHeadersBindOriginalButDoNotReplaceGateFencing(String operation) throws Exception {
        ObjectNode vectors;
        try (var stream = getClass().getResourceAsStream("/closure-contract/commands.json")) {
            vectors = CanonicalJson.object(json, stream.readAllBytes());
        }
        var vector = vectors.required(operation);
        var original = vector.required("originalPreimage");
        var stable = (ObjectNode) vector.required("closureStableBody");
        var target = json.treeToValue(stable, ClosureBindingLookup.Target.class);
        assertTrue(stable.size() == 10 && stable.equals(json.valueToTree(target)), "Exact stable Closure projection");
        assertEquals(operation, target.operation());
        assertTrue(CanonicalJson.sha256(original).equals(target.payloadHash()), "Original H");
        if ("CANCEL".equals(operation)) {
            assertEquals(json.createArrayNode().add(operation).add(target.orderId()).add("ORDER_EXPIRED")
                    .add(target.intentId().toString()).add(target.commandId().toString()), original);
        } else {
            for (String field : Set.of("operation", "orderId", "intentId")) {
                assertEquals(stable.required(field), original.required(field));
            }
        }
        boolean capture = "CAPTURE".equals(operation);
        String owner = capture ? "payment-service" : "inventory-service";
        assertEquals(owner, vector.required("destinationService").textValue());
        if (capture) {
            for (String field : Set.of("commandId", "attemptId", "obligationId", "ownerPrincipalId")) {
                assertTrue(stable.required(field).isTextual() && stable.get(field).equals(original.required(field)), field);
            }
            assertTrue(stable.required("resourceId").isNull());
        } else {
            assertTrue(target.attemptId() == null && target.obligationId() == null && target.ownerPrincipalId() == null);
            assertEquals("CANCEL".equals(operation) ? target.orderId() : original.required("reservationId").textValue(),
                    target.resourceId());
        }
        String id = target.orderId();
        String originalKey = switch (operation) {
            case "RESERVE" -> "reserve:" + id + ":v1";
            case "COMMIT" -> "inventory:commit:" + id + ":" + target.resourceId() + ":v1";
            case "CANCEL" -> "inventory:cancel:" + id + ":v1";
            case "CAPTURE" -> "payment:capture:" + target.obligationId() + ":" + target.attemptId() + ":v1";
            default -> throw new AssertionError("Unsupported operation");
        };
        assertTrue(originalKey.equals(vector.required("originalKey").textValue()), "Original key");
        String closureKey = "closure:" + owner + ":" + operation + ":" + target.commandId() + ":"
                + (capture ? target.attemptId() : target.resourceId()) + ":v1";
        assertTrue(closureKey.equals(vector.required("closureKey").textValue()), "Closure key");

        var headers = vector.required("closureHeaders");
        assertEquals(3, headers.size());
        var c = UUID.fromString(headers.required("X-Closure-Intent-Id").textValue());
        var command = UUID.fromString(headers.required("X-Closure-Command-Id").textValue());
        assertEquals(c.toString(), headers.get("X-Closure-Intent-Id").textValue());
        assertEquals(command.toString(), headers.get("X-Closure-Command-Id").textValue());
        assertFalse(c.equals(target.intentId()) || command.equals(target.commandId()));
        String k = headers.required("X-Closure-Request-Hash").textValue();
        assertTrue(CanonicalJson.sha256(stable).equals(k), "Closure K");
        assertFalse(k.equals(target.payloadHash()), "Different hash roles for fixture");
        for (var field : stable.properties()) {
            var changed = stable.deepCopy().put(field.getKey(), "altered");
            assertFalse(CanonicalJson.sha256(changed).equals(k), "K covers " + field.getKey());
        }

        var gate = new OrderGateAuthority(null, null, null, json, Duration.ofSeconds(1), Duration.ZERO);
        var invocation = UUID.randomUUID();
        var token = UUID.randomUUID();
        var first = new OrderGateAuthority.Invocation(invocation, id, c, "CLOSURE", command, "TX-1",
                target.attemptId(), target.payloadHash(), token, 7, owner);
        var body = (ObjectNode) json.valueToTree(first);
        assertTrue(gate.requestHash(first).equals(CanonicalJson.sha256(body)), "Gate hash covers whole body");
        for (var field : Set.of("claimToken", "generation", "targetTransactionId", "invocationId")) {
            var changed = body.deepCopy();
            if (field.equals("generation")) changed.put(field, 8);
            else changed.put(field, UUID.randomUUID().toString());
            var next = json.treeToValue(changed, OrderGateAuthority.Invocation.class);
            assertFalse(gate.requestHash(first).equals(gate.requestHash(next)), "Gate binds " + field);
        }
    }
}
