package com.example.orderworkflow.payment.api;

import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import static java.nio.charset.StandardCharsets.UTF_8;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class PaymentCaptureClosureRequestTests {
    private final ObjectMapper json = new ObjectMapper();
    // Share the reviewed CR-49-C/O vectors; Surefire's working directory is the module root.
    private final Path vectors = Path.of("..", "order-service", "src", "test", "resources",
            "closure-contract", "commands.json");

    private record Sample(MockHttpServletRequest request, ObjectNode body) {}

    private Sample sample() throws Exception {
        var vector = json.readTree(vectors.toFile()).required("CAPTURE");
        ObjectNode body = vector.required("closureStableBody").deepCopy();
        body.put("claimToken", "00000008-0000-4000-8000-000000000001").put("generation", 1);
        var request = new MockHttpServletRequest();
        vector.required("closureHeaders").fields().forEachRemaining(e ->
                request.addHeader(e.getKey(), e.getValue().textValue()));
        request.addHeader("X-Command-Id", body.required("commandId").textValue());
        request.addHeader("Idempotency-Key", vector.required("closureKey").textValue());
        request.addHeader("X-Correlation-Id", "payment-test");
        return new Sample(request, body);
    }

    @org.junit.jupiter.api.Test
    void acceptsReviewedProjectionAndKeepsRequestHashAcrossTakeover() throws Exception {
        var sample = sample();
        var first = PaymentCaptureClosureRequest.parse(sample.request(), json.writeValueAsBytes(sample.body()));
        assertEquals(sample.body().required("attemptId").textValue(), first.attemptId().toString());
        assertEquals(sample.body().required("obligationId").textValue(), first.obligationId().toString());
        assertEquals("USER-001", first.ownerPrincipalId());
        assertEquals(sample.request().getHeader("X-Closure-Request-Hash"), first.requestHash());
        assertEquals(sample.body().get("payloadHash").textValue(), first.originalHash());
        sample.body().put("generation", 2).put("claimToken", "00000008-0000-4000-8000-000000000002");
        var next = PaymentCaptureClosureRequest.parse(sample.request(), json.writeValueAsBytes(sample.body()));
        assertEquals(first.requestHash(), next.requestHash());
        assertEquals(2, next.generation());
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Closure-Intent-Id", "X-Closure-Command-Id", "X-Closure-Request-Hash"})
    void requiresExactlyOneValue(String header) throws Exception {
        var sample = sample();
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
    @ValueSource(strings = {"payloadHash", "closureId", "resourceId", "attemptId", "intentId", "commandId", "operation", "ownerPrincipalId"})
    void rejectsAlteredBinding(String field) throws Exception {
        var sample = sample();
        String replacement = switch (field) {
            case "payloadHash" -> "a".repeat(64);
            case "commandId" -> sample.request().getHeader("X-Closure-Command-Id");
            case "attemptId" -> "invalid-uuid";
            case "operation" -> "REFUND";
            case "intentId" -> sample.request().getHeader("X-Closure-Intent-Id");
            default -> "altered";
        };
        sample.body().put(field, replacement);
        byte[] wire = json.writeValueAsBytes(sample.body());
        var failure = assertThrows(PaymentException.class, () -> PaymentCaptureClosureRequest.parse(sample.request(), wire));
        assertEquals(400, failure.status());
        assertEquals(changesOnlyHashPreimage(field) ? "INVALID_PAYLOAD_HASH" : "VALIDATION_ERROR", failure.code());
    }

    private void assertRejected(Sample sample, byte[] wire, String expectedCode) {
        var failure = assertThrows(PaymentException.class, () -> PaymentCaptureClosureRequest.parse(sample.request(), wire));
        assertEquals(400, failure.status());
        assertEquals(expectedCode, failure.code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "trailing", "invalidUtf8", "missing", "extra"})
    void rejectsInvalidWire(String scenario) throws Exception {
        var sample = sample();
        String body = json.writeValueAsString(sample.body());
        byte[] wire = switch (scenario) {
            case "duplicate" -> (body.substring(0, body.length() - 1) + ",\"generation\":1}").getBytes(UTF_8);
            case "trailing" -> (body + " {}").getBytes(UTF_8);
            case "invalidUtf8" -> {
                byte[] bytes = body.getBytes(UTF_8);
                bytes[body.indexOf("CLOSE-001")] = (byte) 0xff;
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
        var sample = sample();
        sample.body().set("generation", json.readTree(literal));
        assertRejected(sample, json.writeValueAsBytes(sample.body()), "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"attemptId", "obligationId", "ownerPrincipalId", "resourceId"})
    void enforcesPaymentScope(String field) throws Exception {
        var sample = sample();
        if (field.equals("resourceId")) {
            sample.body().put(field, "RSV-001");
        } else {
            sample.body().putNull(field);
        }
        assertRejected(sample, json.writeValueAsBytes(sample.body()), "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @CsvSource({
            "X-Closure-Intent-Id,1-0-4-8-1,VALIDATION_ERROR",
            "X-Closure-Command-Id,FFFFFFFF-0000-4000-8000-000000000001,VALIDATION_ERROR",
            "X-Closure-Request-Hash,not-hex,INVALID_PAYLOAD_HASH",
            "X-Command-Id,1-0-4-8-1,VALIDATION_ERROR",
            "X-Command-Id,00000007-0000-4000-8000-000000000001,HEADER_BODY_MISMATCH",
            "Idempotency-Key,invalid-key,VALIDATION_ERROR"
    })
    void rejectsWrongHeaderValue(String header, String replacement, String expectedCode) throws Exception {
        var sample = sample();
        sample.request().removeHeader(header);
        sample.request().addHeader(header, replacement);
        assertRejected(sample, json.writeValueAsBytes(sample.body()), expectedCode);
    }

    @ParameterizedTest
    @CsvSource({"obligationId,VALIDATION_ERROR", "intentId,VALIDATION_ERROR", "commandId,VALIDATION_ERROR", "claimToken,VALIDATION_ERROR",
            "payloadHash,INVALID_PAYLOAD_HASH"})
    void rejectsMalformedBodyIdentityOrHash(String field, String expectedCode) throws Exception {
        var sample = sample();
        sample.body().put(field, "malformed");
        assertRejected(sample, json.writeValueAsBytes(sample.body()), expectedCode);
    }


    private static void replaceHeader(Sample sample, String name, String value) {
        sample.request().removeHeader(name);
        sample.request().addHeader(name, value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingAttempt", "nonNullResource", "invalidGeneration"})
    void structuralDefectPrecedesCommandMismatchAndMalformedHash(String defect) throws Exception {
        var sample = sample();
        switch (defect) {
            case "missingAttempt" -> sample.body().remove("attemptId");
            case "nonNullResource" -> sample.body().put("resourceId", "RSV-001");
            case "invalidGeneration" -> sample.body().put("generation", 0);
            default -> throw new AssertionError(defect);
        }
        replaceHeader(sample, "X-Closure-Request-Hash", "bad-hash");
        replaceHeader(sample, "X-Command-Id", sample.request().getHeader("X-Closure-Command-Id"));
        assertRejected(sample, json.writeValueAsBytes(sample.body()), "VALIDATION_ERROR");
    }

    @org.junit.jupiter.api.Test
    void canonicalCommandMismatchPrecedesMalformedHash() throws Exception {
        var sample = sample();
        replaceHeader(sample, "X-Closure-Request-Hash", "bad-hash");
        replaceHeader(sample, "X-Command-Id", sample.request().getHeader("X-Closure-Command-Id"));
        assertRejected(sample, json.writeValueAsBytes(sample.body()), "HEADER_BODY_MISMATCH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"attemptId", "ownerPrincipalId"})
    void changedValidScopeWithMatchingKeyRejectsStaleHash(String field) throws Exception {
        var sample = sample();
        if (field.equals("attemptId")) {
            String attempt = "00000003-0000-4000-8000-000000000002";
            sample.body().put(field, attempt);
            replaceHeader(sample, "Idempotency-Key", "closure:payment-service:CAPTURE:"
                    + sample.body().required("commandId").textValue() + ":" + attempt + ":v1");
        } else {
            sample.body().put(field, "USER-002");
        }
        assertRejected(sample, json.writeValueAsBytes(sample.body()), "INVALID_PAYLOAD_HASH");
    }

    private static boolean changesOnlyHashPreimage(String field) {
        return field.equals("payloadHash") || field.equals("closureId") || field.equals("ownerPrincipalId");
    }
}
