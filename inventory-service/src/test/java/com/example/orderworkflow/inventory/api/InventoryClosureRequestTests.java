package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import static java.nio.charset.StandardCharsets.UTF_8;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
        assertRejected(sample, wire, "VALIDATION_ERROR");
        sample.request().addHeader(header, value);
        sample.request().addHeader(header.toLowerCase(java.util.Locale.ROOT), value);
        assertRejected(sample, wire, "VALIDATION_ERROR");
        sample.request().removeHeader(header);
        sample.request().addHeader(header, value + "," + value);
        assertRejected(sample, wire, "VALIDATION_ERROR");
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

    private void assertRejected(Sample sample, byte[] wire, String expectedCode) {
        var failure = assertThrows(InventoryException.class, () -> InventoryClosureRequest.parse(sample.request(), wire));
        assertEquals(400, failure.status());
        assertEquals(expectedCode, failure.code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "trailing", "invalidUtf8", "missing", "extra"})
    void rejectsInvalidWire(String scenario) throws Exception {
        var sample = sample("RESERVE");
        String body = json.writeValueAsString(sample.body());
        byte[] wire = switch (scenario) {
            case "duplicate" -> (body.substring(0, body.length() - 1) + ",\"generation\":1}").getBytes(UTF_8);
            case "trailing" -> (body + " {}").getBytes(UTF_8);
            case "invalidUtf8" -> {
                byte[] bytes = body.getBytes(UTF_8);
                bytes[body.indexOf("CLOSE-INV-1")] = (byte) 0xff;
                yield bytes;
            }
            case "missing" -> {
                sample.body().remove("attemptId");
                yield json.writeValueAsBytes(sample.body());
            }
            case "extra" -> json.writeValueAsBytes(sample.body().put("extra", true));
            default -> throw new AssertionError(scenario);
        };
        assertRejected(sample, wire, "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "9223372036854775808", "1.5", "\"1\""})
    void rejectsInvalidGeneration(String literal) throws Exception {
        var sample = sample("COMMIT");
        sample.body().set("generation", json.readTree(literal));
        assertRejected(sample, json.writeValueAsBytes(sample.body()), "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESERVE", "COMMIT", "CANCEL"})
    void enforcesExplicitScopeNullability(String operation) throws Exception {
        for (String field : java.util.List.of("attemptId", "obligationId", "ownerPrincipalId", "resourceId")) {
            var sample = sample(operation);
            if (field.equals("resourceId")) {
                sample.body().putNull(field);
            } else {
                sample.body().put(field, "00000001-0000-4000-8000-000000000001");
            }
            assertRejected(sample, json.writeValueAsBytes(sample.body()), "VALIDATION_ERROR");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "X-Closure-Intent-Id,1-0-4-8-1,VALIDATION_ERROR",
            "X-Closure-Command-Id,FFFFFFFF-0000-4000-8000-000000000001,VALIDATION_ERROR",
            "X-Closure-Request-Hash,not-hex,INVALID_PAYLOAD_HASH",
            "X-Command-Id,00000007-0000-4000-8000-000000000001,HEADER_BODY_MISMATCH",
            "Idempotency-Key,invalid-key,VALIDATION_ERROR"
    })
    void rejectsWrongHeaderValue(String header, String replacement, String expectedCode) throws Exception {
        var sample = sample("RESERVE");
        sample.request().removeHeader(header);
        sample.request().addHeader(header, replacement);
        assertRejected(sample, json.writeValueAsBytes(sample.body()), expectedCode);
    }

    @ParameterizedTest
    @CsvSource({"intentId,VALIDATION_ERROR", "commandId,VALIDATION_ERROR", "claimToken,VALIDATION_ERROR",
            "payloadHash,INVALID_PAYLOAD_HASH"})
    void rejectsMalformedBodyIdentityOrHash(String field, String expectedCode) throws Exception {
        var sample = sample("RESERVE");
        sample.body().put(field, "malformed");
        assertRejected(sample, json.writeValueAsBytes(sample.body()), expectedCode);
    }


    private static boolean changesOnlyHashPreimage(String field) {
        return field.equals("payloadHash") || field.equals("closureId");
    }
}
