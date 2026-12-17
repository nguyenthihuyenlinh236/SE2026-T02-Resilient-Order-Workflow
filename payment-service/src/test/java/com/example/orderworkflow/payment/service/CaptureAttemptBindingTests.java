package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CaptureAttemptBindingTests {
    static final CanonicalCaptureCommand COMMAND = new CanonicalCaptureCommand(
            UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64),
            "ORDER-1", UUID.randomUUID(), UUID.randomUUID(), "OWNER-1", "100.00", "VND", "capture-key");

    static ObjectNode binding() {
        return new ObjectMapper().createObjectNode()
                .put("intentId", COMMAND.intentId().toString())
                .put("commandId", COMMAND.commandId().toString())
                .put("obligationId", COMMAND.obligationId().toString())
                .put("attemptId", COMMAND.attemptId().toString())
                .put("orderId", COMMAND.orderId())
                .put("ownerPrincipalId", COMMAND.ownerPrincipalId())
                .put("payloadHash", COMMAND.payloadHash())
                .put("ordinal", 2);
    }

    @Test
    void createsGrantFromExactBinding() {
        assertThat(verify(binding().toString()))
                .isEqualTo(new CanonicalCaptureService.VerifiedAttempt("OWNER-1", COMMAND.payloadHash(), 2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"intentId", "commandId", "obligationId", "attemptId",
            "orderId", "ownerPrincipalId", "payloadHash"})
    void rejectsEachMismatchingField(String field) {
        assertUnavailable(binding().put(field, "different").toString());
    }

    @Test
    void rejectsExtraDuplicateAndInvalidOrdinal() {
        assertUnavailable(binding().put("extra", true).toString());
        assertUnavailable(binding().put("ordinal", 0).toString());
        assertUnavailable(binding().put("ordinal", "2").toString());
        assertUnavailable(binding().toString().replace("\"ordinal\":2", "\"ordinal\":2,\"ordinal\":2"));
    }

    private static CanonicalCaptureService.VerifiedAttempt verify(String body) {
        return CaptureAttemptBinding.verify(COMMAND, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertUnavailable(String body) {
        assertThatThrownBy(() -> verify(body)).isInstanceOfSatisfying(PaymentException.class, error -> {
            assertThat(error.status()).isEqualTo(503);
            assertThat(error.code()).isEqualTo("SERVICE_UNAVAILABLE");
        });
    }
}
