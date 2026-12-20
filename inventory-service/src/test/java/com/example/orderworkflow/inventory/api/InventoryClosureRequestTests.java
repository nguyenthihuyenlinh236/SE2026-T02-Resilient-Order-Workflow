package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class InventoryClosureRequestTests {
    private final ObjectMapper json = new ObjectMapper();
    // Share the reviewed CR-49-C/O vectors; Surefire's working directory is the module root.
    private final Path vectors = Path.of("..", "order-service", "src", "test", "resources",
            "closure-contract", "commands.json");

    private record Sample(MockHttpServletRequest request, ObjectNode body) {}

    private Sample sample(String operation) throws Exception {
        var vector = json.readTree(vectors.toFile()).required(operation);
        ObjectNode body = vector.required("closureStableBody").deepCopy();
        body.put("claimToken", "00000008-0000-4000-8000-000000000001").put("generation", 1);
        var request = new MockHttpServletRequest();
        vector.required("closureHeaders").fields().forEachRemaining(e ->
                request.addHeader(e.getKey(), e.getValue().textValue()));
        request.addHeader("X-Command-Id", body.required("commandId").textValue());
        request.addHeader("Idempotency-Key", vector.required("closureKey").textValue());
        request.addHeader("X-Correlation-Id", "inventory-test");
        return new Sample(request, body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESERVE", "COMMIT", "CANCEL"})
    void acceptsReviewedProjectionAndKeepsRequestHashAcrossTakeover(String operation) throws Exception {
        var sample = sample(operation);
        var first = InventoryClosureRequest.parse(sample.request(), json.writeValueAsBytes(sample.body()));
        assertEquals(operation, first.operation());
        assertEquals(sample.body().get("resourceId").textValue(), first.resourceId());
        assertEquals(sample.body().get("payloadHash").textValue(), first.originalHash());
        sample.body().put("generation", 2).put("claimToken", "00000008-0000-4000-8000-000000000002");
        var next = InventoryClosureRequest.parse(sample.request(), json.writeValueAsBytes(sample.body()));
        assertEquals(first.requestHash(), next.requestHash());
        assertEquals(2, next.generation());
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Closure-Intent-Id", "X-Closure-Command-Id", "X-Closure-Request-Hash"})
    void requiresExactlyOneValue(String header) throws Exception {
        var sample = sample("RESERVE");
        byte[] wire = json.writeValueAsBytes(sample.body());
        String value = sample.request().getHeader(header);
        sample.request().removeHeader(header);
        assertThrows(InventoryException.class, () -> InventoryClosureRequest.parse(sample.request(), wire));
        sample.request().addHeader(header, value);
        sample.request().addHeader(header.toLowerCase(java.util.Locale.ROOT), value);
        assertThrows(InventoryException.class, () -> InventoryClosureRequest.parse(sample.request(), wire));
        sample.request().removeHeader(header);
        sample.request().addHeader(header, value + "," + value);
        assertThrows(InventoryException.class, () -> InventoryClosureRequest.parse(sample.request(), wire));
    }

    @ParameterizedTest
    @ValueSource(strings = {"payloadHash", "closureId", "resourceId", "attemptId", "intentId"})
    void rejectsAlteredBinding(String field) throws Exception {
        var sample = sample("CANCEL");
        String replacement = switch (field) {
            case "payloadHash" -> "a".repeat(64);
            case "intentId" -> sample.request().getHeader("X-Closure-Intent-Id");
            default -> "altered";
        };
        sample.body().put(field, replacement);
        byte[] wire = json.writeValueAsBytes(sample.body());
        var failure = assertThrows(InventoryException.class, () -> InventoryClosureRequest.parse(sample.request(), wire));
        assertEquals(400, failure.status());
        assertEquals(changesOnlyHashPreimage(field) ? "INVALID_PAYLOAD_HASH" : "VALIDATION_ERROR", failure.code());
    }

    private static boolean changesOnlyHashPreimage(String field) {
        return field.equals("payloadHash") || field.equals("closureId");
    }
}
