package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CanonicalCaptureCommandTests {
    private static final String COMMAND = "00000002-0000-4000-8000-000000000004";
    private static final String OBLIGATION = "00000004-0000-4000-8000-000000000001";
    private static final String ATTEMPT = "00000003-0000-4000-8000-000000000001";
    private static final String KEY = "payment:capture:" + OBLIGATION + ":" + ATTEMPT + ":v1";
    private static final String HASH = "a".repeat(64);
    private static final String BODY = """
            {"commandId":"%s","correlationId":"trace-1","intentId":"00000001-0000-4000-8000-000000000004",
             "claimToken":"abcdef01-0000-4000-8000-000000000001","generation":7,"payloadHash":"%s",
             "orderId":"ORD-1","obligationId":"%s","attemptId":"%s","ownerPrincipalId":"OWNER-1",
             "amount":"100.00","currency":"VND"}
            """.formatted(COMMAND, HASH, OBLIGATION, ATTEMPT);

    @Test
    void preservesCanonicalIdentityAndDecimalScale() {
        var command = parse(BODY, COMMAND, "trace-1", KEY);
        assertThat(command.commandId().toString()).isEqualTo(COMMAND);
        assertThat(command.obligationId().toString()).isEqualTo(OBLIGATION);
        assertThat(command.attemptId().toString()).isEqualTo(ATTEMPT);
        assertThat(command.idempotencyKey()).isEqualTo(KEY);
        assertThat(command.ownerPrincipalId()).isEqualTo("OWNER-1");
        assertThat(command.amount()).isEqualTo("100.00");
        assertThat(command.generation()).isEqualTo(7);
    }

    @Test
    void rejectsTracingMismatchAndWrongStableKey() {
        assertCode(() -> parse(BODY, ATTEMPT, "trace-1", KEY), "HEADER_BODY_MISMATCH");
        assertCode(() -> parse(BODY, COMMAND, "trace-2", KEY), "HEADER_BODY_MISMATCH");
        assertCode(() -> parse(BODY, COMMAND, "trace-1", null), "VALIDATION_ERROR");
        assertCode(() -> parse(BODY, COMMAND, "trace-1", "payment:capture:ORD-1:v1"), "VALIDATION_ERROR");
        assertCode(() -> parse(BODY, COMMAND, "trace-1", KEY.replace(ATTEMPT, COMMAND)), "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.0", "0", "\"7\"", "9223372036854775808"})
    void rejectsNonPositiveOrNonIntegerGeneration(String value) {
        assertInvalid(BODY.replace("\"generation\":7", "\"generation\":" + value));
    }

    @Test
    void rejectsNoncanonicalIdsAndMalformedFields() {
        assertInvalid(BODY.replace("abcdef01", "ABCDEF01"));
        assertInvalid(BODY.replace(OBLIGATION, "1-1-1-1-1"));
        assertInvalid(BODY.replace(ATTEMPT, ""));
        assertInvalid(BODY.replace("\"100.00\"", "100.00"));
        assertInvalid(BODY.replace("\"100.00\"", "\"0.00\""));
        assertInvalid(BODY.replace("\"VND\"", "\"USD\""));
        assertInvalid(BODY.replace("\"generation\":7", "\"generation\":7,\"generation\":7"));
        assertInvalid(BODY.replace("\"generation\":7", "\"extra\":7"));
        assertInvalid(BODY + "{}");
        assertCode(() -> parse(BODY.replace(HASH, "F".repeat(64)), COMMAND, "trace-1", KEY),
                "INVALID_PAYLOAD_HASH");
    }

    private static CanonicalCaptureCommand parse(String body, String command, String correlation, String key) {
        return CanonicalCaptureCommand.parse(body.getBytes(StandardCharsets.UTF_8), command, correlation, key);
    }

    private static void assertInvalid(String body) {
        assertCode(() -> parse(body, COMMAND, "trace-1", KEY), "VALIDATION_ERROR");
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(PaymentException.class, error -> {
            assertThat(error.status()).isEqualTo(400);
            assertThat(error.code()).isEqualTo(code);
        });
    }
}
