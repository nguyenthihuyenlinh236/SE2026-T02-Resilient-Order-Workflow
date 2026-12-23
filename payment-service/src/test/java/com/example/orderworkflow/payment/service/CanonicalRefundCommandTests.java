package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CanonicalRefundCommandTests {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final UUID COMMAND =
            UUID.fromString("11111111-1111-4111-8111-111111111111");

    private static final UUID INTENT =
            UUID.fromString("22222222-2222-4222-8222-222222222222");

    private static final UUID TOKEN =
            UUID.fromString("33333333-3333-4333-8333-333333333333");

    private static final CanonicalRefundIdentity IDENTITY =
            new CanonicalRefundIdentity(
                    "ORDER-1", "PAYMENT-1",
                    CanonicalRefundIdentity.Reason.ORDER_FAILED,
                    INTENT, COMMAND);

    private ObjectNode body() {
        return JSON.createObjectNode()
                .put("commandId", COMMAND.toString())
                .put("orderId", IDENTITY.orderId())
                .put("reason", IDENTITY.reason().name())
                .put("correlationId", "trace-1")
                .put("intentId", INTENT.toString())
                .put("claimToken", TOKEN.toString())
                .put("generation", 1)
                .put("payloadHash", IDENTITY.payloadHash());
    }

    private CanonicalRefundCommand parse(ObjectNode body) {
        return parseWire(body.toString());
    }

    private CanonicalRefundCommand parseWire(String wire) {
        return CanonicalRefundCommand.parse(
                IDENTITY.paymentId(),
                wire.getBytes(StandardCharsets.UTF_8),
                COMMAND.toString(), "trace-1",
                IDENTITY.idempotencyKey());
    }

    private void rejects(ObjectNode body) {
        assertThatThrownBy(() -> parse(body))
                .isInstanceOf(PaymentException.class);
    }

    @Test
    void acceptsCanonicalRefund() {
        var parsed = parse(body());

        assertThat(parsed.identity()).isEqualTo(IDENTITY);
        assertThat(parsed.claimToken()).isEqualTo(TOKEN);
        assertThat(parsed.generation()).isEqualTo(1);
        assertThat(parsed.correlationId()).isEqualTo("trace-1");
    }

    @Test
    void fencingAndTracingDoNotChangeBusinessIdentity() {
        var changed = body()
                .put("claimToken", UUID.randomUUID().toString())
                .put("generation", 2)
                .put("correlationId", "trace-2");

        var parsed = CanonicalRefundCommand.parse(
                IDENTITY.paymentId(),
                changed.toString().getBytes(StandardCharsets.UTF_8),
                COMMAND.toString(), "trace-2",
                IDENTITY.idempotencyKey());

        assertThat(parsed.identity()).isEqualTo(IDENTITY);
        assertThat(parsed.generation()).isEqualTo(2);
        assertThat(parsed.claimToken()).isNotEqualTo(TOKEN);
    }

    @Test
    void rejectsHeaderBodyMismatch() {
        rejects(body().put("commandId", UUID.randomUUID().toString()));
        rejects(body().put("correlationId", "different-trace"));
    }

    @Test
    void rejectsWrongKeyAndPaymentPath() {
        byte[] wire = body().toString().getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> CanonicalRefundCommand.parse(
                IDENTITY.paymentId(), wire,
                COMMAND.toString(), "trace-1",
                IDENTITY.idempotencyKey().replace(":v1", ":v2")))
                .isInstanceOf(PaymentException.class);

        assertThatThrownBy(() -> CanonicalRefundCommand.parse(
                "OTHER-PAYMENT", wire,
                COMMAND.toString(), "trace-1",
                IDENTITY.idempotencyKey()))
                .isInstanceOf(PaymentException.class);
    }

    @Test
    void rejectsInvalidHashAndChangedBusinessIdentity() {
        rejects(body().put("payloadHash", "a".repeat(64)));
        rejects(body().put("payloadHash", "A".repeat(64)));
        rejects(body().put("reason", "ORDER_EXPIRED"));
        rejects(body().put("intentId", UUID.randomUUID().toString()));
    }

    @Test
    void rejectsInvalidUuid() {
        rejects(body().put("claimToken", "1-1-1-1-1"));
        rejects(body().put("intentId", "not-a-uuid"));
        rejects(body().put("claimToken",
                "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"));
    }

    @Test
    void rejectsInvalidGeneration() {
        rejects(body().put("generation", 0));
        rejects(body().put("generation", -1));
        rejects(body().put("generation", 1.5));
        rejects(body().put("generation", "1"));
        rejects(body().putNull("generation"));
    }

    @Test
    void rejectsInvalidReasonAndMissingFields() {
        rejects(body().put("reason", "UNKNOWN"));
        rejects(body().putNull("reason"));

        var missing = body();
        missing.remove("intentId");
        rejects(missing);
    }

    @Test
    void rejectsCallerSuppliedFinancialAuthority() {
        for (String field : java.util.List.of(
                "amount", "currency", "ownerPrincipalId",
                "obligationId", "attemptId", "successfulAttemptId",
                "paymentId")) {
            rejects(body().put(field, "untrusted"));
        }
    }

    @Test
    void rejectsDuplicateFieldsAndTrailingTokens() {
        String wire = body().toString();

        String duplicate = wire.substring(0, wire.length() - 1)
                + ",\"generation\":2}";

        assertThatThrownBy(() -> parseWire(duplicate))
                .isInstanceOf(PaymentException.class);

        assertThatThrownBy(() -> parseWire(wire + "{}"))
                .isInstanceOf(PaymentException.class);

        assertThatThrownBy(() -> parseWire("[]"))
                .isInstanceOf(PaymentException.class);
    }
}
