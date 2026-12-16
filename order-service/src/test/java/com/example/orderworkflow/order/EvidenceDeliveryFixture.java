package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

/** Projects an immutable owner proof into a reusable normal Evidence delivery request. */
final class EvidenceDeliveryFixture {
    private static final Set<String> PROOF_ONLY = Set.of("commandKey", "result", "closure", "tombstone");

    private EvidenceDeliveryFixture() {}

    static HttpRequest request(ObjectMapper json, byte[] proof, URI order, String token, String correlation,
            Duration timeout) throws Exception {
        var envelope = CanonicalJson.object(json, proof);
        assertThat(envelope.size()).isEqualTo(20);
        assertThat(envelope.hasNonNull("commandKey")).isTrue();
        assertThat(envelope.hasNonNull("result")).isTrue();
        assertThat(envelope.required("closure").isNull()).isTrue();
        assertThat(envelope.required("tombstone").isNull()).isTrue();
        envelope.remove(PROOF_ONLY);
        assertThat(envelope.propertyStream().map(java.util.Map.Entry::getKey)).containsExactlyInAnyOrder(
                "evidenceId", "sourceService", "orderId", "intentId", "operation", "commandId", "attemptId",
                "resourceId", "status", "reasonCode", "amount", "currency", "resourceVersion", "observedAt",
                "commandPayloadHash", "evidenceHash");
        String source = envelope.required("sourceService").textValue();
        String operation = envelope.required("operation").textValue();
        String id = envelope.required("evidenceId").textValue();
        var preimage = envelope.deepCopy();
        assertThat(preimage.remove("evidenceHash").textValue()).isEqualTo(CanonicalJson.sha256(preimage));
        return HttpRequest.newBuilder(order.resolve("/internal/v1/saga/evidence")).timeout(timeout)
                .header("Authorization", "Bearer " + token).header("X-Correlation-Id", correlation)
                .header("X-Command-Id", envelope.required("commandId").textValue())
                .header("Idempotency-Key", "evidence:" + source + ":" + operation + ":" + id + ":v1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(CanonicalJson.encode(envelope)
                        .getBytes(StandardCharsets.UTF_8))).build();
    }
}
