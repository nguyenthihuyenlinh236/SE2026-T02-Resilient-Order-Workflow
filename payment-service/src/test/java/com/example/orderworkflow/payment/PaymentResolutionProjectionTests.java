package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** API14 §6.3/13.4 contract vectors only. These projections are not an owner proof store. */
class PaymentResolutionProjectionTests {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ATTEMPT = "00000003-0000-4000-8000-000000000001";
    private static final String H = "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf";

    private static String hash(ObjectNode node) throws Exception {
        var sorted = new TreeMap<String, Object>();
        node.fields().forEachRemaining(e -> sorted.put(e.getKey(), e.getValue()));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(sorted)));
    }

    private static ObjectNode envelope(ObjectNode proof) throws Exception {
        var fields = proof.deepCopy();
        fields.remove(List.of("commandKey", "closure", "result", "tombstone"));
        fields.put("evidenceHash", hash(fields));
        assertThat(fields.size()).isEqualTo(16);
        return fields;
    }

    @Test
    void noEffectPreservesOriginalCaptureHashAndSeparatesClosureRequestHash() throws Exception {
        var request = JSON.createObjectNode().put("closureId", "CLOSE-001").put("orderId", "ORD-001")
                .put("intentId", "00000001-0000-4000-8000-000000000004").put("operation", "CAPTURE")
                .put("commandId", "00000002-0000-4000-8000-000000000004").put("attemptId", ATTEMPT)
                .put("obligationId", "00000004-0000-4000-8000-000000000001").putNull("resourceId")
                .put("ownerPrincipalId", "USER-001").put("payloadHash", H)
                .put("claimToken", "00000005-0000-4000-8000-000000000005").put("generation", 8);
        var preimage = request.deepCopy();
        preimage.remove(List.of("claimToken", "generation"));
        String k = hash(preimage);
        assertThat(k).isEqualTo("e75276a5f8cd152caa336c5f4b98af00f7578a1ef7ba9f21ff9ae988ac5c1fce");

        var proof = JSON.createObjectNode();
        for (String name : List.of("orderId", "intentId", "operation", "commandId", "attemptId", "resourceId")) {
            proof.set(name, request.get(name));
        }
        proof.put("sourceService", "payment-service").put("status", "NO_EFFECT")
                .put("reasonCode", "COMMAND_CLOSED_BEFORE_EFFECT").putNull("amount").putNull("currency")
                .put("resourceVersion", 1).put("commandPayloadHash", request.get("payloadHash").asText())
                .put("evidenceId", "EVID-CLOSE-001").put("observedAt", "2026-12-03T08:10:00Z")
                .put("commandKey", "payment:capture:" + request.path("obligationId").asText() + ":" + ATTEMPT + ":v1")
                .putNull("result");
        proof.putObject("closure").put("closureId", "CLOSE-001").put("closureRequestHash", k)
                .put("closureKey", "closure:payment-service:CAPTURE:" + request.path("commandId").asText()
                        + ":" + ATTEMPT + ":v1")
                .put("generation", 8).put("closedAt", "2026-12-03T08:10:00Z").putNull("effectId");
        var fence = proof.putObject("tombstone").put("closedGeneration", 8);
        for (String name : List.of("intentId", "commandId", "attemptId", "resourceId", "commandPayloadHash")) {
            fence.set(name, proof.get(name));
        }
        assertThat(fence.get("commandPayloadHash").asText()).isEqualTo(H).isNotEqualTo(k);
        assertThat(fence.get("resourceId").isNull()).isTrue();
        assertThat(envelope(proof).get("evidenceHash").asText())
                .isEqualTo("1cf5cb572f080ee3f8f0c9bbc01ff10f5e8721322a327533016631d53e832759");
    }

    @Test
    void refundUsesSuccessfulAttemptAndPaymentResourceWithoutClosureMetadata() throws Exception {
        var id = new CanonicalRefundIdentity("ORD-001", "PAY-001", CanonicalRefundIdentity.Reason.ORDER_EXPIRED,
                UUID.fromString("00000001-0000-4000-8000-000000000005"),
                UUID.fromString("00000002-0000-4000-8000-000000000005"));
        var proof = JSON.createObjectNode().put("sourceService", "payment-service").put("operation", "REFUND")
                .put("intentId", id.intentId().toString()).put("commandId", id.commandId().toString())
                .put("orderId", id.orderId()).put("attemptId", ATTEMPT).put("resourceId", id.paymentId())
                .put("status", "SUCCEEDED").putNull("reasonCode").put("amount", "250000.00").put("currency", "VND")
                .put("resourceVersion", 1).put("observedAt", "2026-10-29T10:16:00Z").put("evidenceId", "TEST-REF-1")
                .put("commandKey", id.idempotencyKey()).put("commandPayloadHash", id.payloadHash())
                .putNull("closure").putNull("tombstone");
        proof.putObject("result").put("refundId", "REF-001").put("paymentId", id.paymentId());
        var evidence = envelope(proof);
        assertThat(evidence.get("commandPayloadHash").asText())
                .isEqualTo("7bb22115ebbc51ee6344bffa76e1b293b5df19f144605eec4b2c902bccc64906");
        assertThat(evidence.get("resourceId")).isEqualTo(proof.at("/result/paymentId"));
        assertThat(evidence.get("attemptId").asText()).isEqualTo(ATTEMPT);
        assertThat(evidence.has("result") || evidence.has("closure") || evidence.has("tombstone")).isFalse();
    }
}
