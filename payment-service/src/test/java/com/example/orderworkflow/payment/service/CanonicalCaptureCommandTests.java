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
    // API14 §6.1 Capture request, including the published digest.
    private static final String HASH = "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf";
    private static final String BODY = """
            {"commandId":"%s","correlationId":"trace-1","intentId":"00000001-0000-4000-8000-000000000004",
             "claimToken":"abcdef01-0000-4000-8000-000000000001","generation":7,"payloadHash":"%s",
             "orderId":"ORD-001","obligationId":"%s","attemptId":"%s","ownerPrincipalId":"USER-001",
             "amount":"250000.00","currency":"VND"}
            """.formatted(COMMAND, HASH, OBLIGATION, ATTEMPT);

    @Test
    void preservesCanonicalIdentityAndDecimalScale() {
        var command = parse(BODY, COMMAND, "trace-1", KEY);
        assertThat(command.commandId().toString()).isEqualTo(COMMAND);
        assertThat(command.obligationId().toString()).isEqualTo(OBLIGATION);
        assertThat(command.attemptId().toString()).isEqualTo(ATTEMPT);
        assertThat(command.idempotencyKey()).isEqualTo(KEY);
        assertThat(command.ownerPrincipalId()).isEqualTo("USER-001");
        assertThat(command.amount()).isEqualTo("250000.00");
        assertThat(command.payloadHash()).isEqualTo(HASH);
        assertThat(command.generation()).isEqualTo(7);
    }

    @Test
    void takeoverAndTracingKeepTheSameBusinessHash() {
        var retry = parse(BODY.replace("abcdef01", "abcdef02").replace("trace-1", "trace-2")
                .replace("\"generation\":7", "\"generation\":8"), COMMAND, "trace-2", KEY);
        assertThat(retry.payloadHash()).isEqualTo(HASH);
        assertThat(retry.generation()).isEqualTo(8);
        assertThat(retry.idempotencyKey()).isEqualTo(KEY);
    }

    @Test
    void rejectsWellFormedHashWhenCanonicalBusinessFieldsDiffer() {
        assertCode(() -> parse(BODY.replace(HASH, "a".repeat(64)), COMMAND, "trace-1", KEY), "INVALID_PAYLOAD_HASH");
        assertCode(() -> parse(BODY.replace("250000.00", "250000.0"), COMMAND, "trace-1", KEY), "INVALID_PAYLOAD_HASH");
        assertCode(() -> parse(BODY.replace("USER-001", "USER-002"), COMMAND, "trace-1", KEY), "INVALID_PAYLOAD_HASH");
        assertCode(() -> parse(BODY.replace("00000001-0000-4000-8000-000000000004",
                "00000001-0000-4000-8000-000000000005"), COMMAND, "trace-1", KEY), "INVALID_PAYLOAD_HASH");
        assertCode(() -> parse(BODY.replace(COMMAND, "00000002-0000-4000-8000-000000000005"),
                "00000002-0000-4000-8000-000000000005", "trace-1", KEY), "INVALID_PAYLOAD_HASH");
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
        assertInvalid(BODY.replace("\"250000.00\"", "250000.00"));
        assertInvalid(BODY.replace("\"250000.00\"", "\"0.00\""));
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
