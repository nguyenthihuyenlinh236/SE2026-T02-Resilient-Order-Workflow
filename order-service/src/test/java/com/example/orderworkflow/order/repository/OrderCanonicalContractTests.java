package com.example.orderworkflow.order.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderCanonicalContractTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void historicalPreF03ReleaseVectorRetainsItsOriginalHash() throws Exception {
        var release = json.readTree("""
                ["RELEASE","ORD-001","RSV-001","INT-RELEASE-001","cmd-release-001"]
                """);
        assertThat(CanonicalJson.sha256(release))
                .isEqualTo("63722f9eb3ba6e4d340b6c0806d2d77abe775c17d6b4c66ad7d97420b7599bef");
    }

    @Test
    void integratedApiReleaseVectorMatchesCanonicalUuidHash() throws Exception {
        var release = json.readTree("""
                ["RELEASE","ORD-001","RSV-001","00000001-0000-4000-8000-000000000002","00000002-0000-4000-8000-000000000002"]
                """);
        assertThat(CanonicalJson.sha256(release))
                .isEqualTo("56ce2aff0117ca57553f137e824e47aec36171765fde607f6855b9f42ba1d9a5");
    }

    @Test
    void commitBusinessHashAndGateRequestHashAreIndependent() throws Exception {
        var business = json.readTree("""
                {"reservationId":"RSV-001","orderId":"ORD-001","operation":"COMMIT",
                "intentId":"20000000-0000-0000-0000-000000000001","commitId":"COMMIT-001"}
                """);
        String businessHash = CanonicalJson.sha256(business);
        assertThat(businessHash).isEqualTo("9349cb9508f1ca639766741c31ac5ab14a0649556760892e712b21df6de0202d");
        var gate = new OrderGateAuthority(null, null, null, json, java.time.Duration.ofSeconds(1), java.time.Duration.ZERO);
        var invocation = new OrderGateAuthority.Invocation(UUID.fromString("10000000-0000-0000-0000-000000000001"),
                "ORD-001", UUID.fromString("20000000-0000-0000-0000-000000000001"), "COMMIT",
                UUID.fromString("30000000-0000-0000-0000-000000000001"), "TX-1", null, businessHash,
                UUID.fromString("40000000-0000-0000-0000-000000000001"), 7, "inventory-service");
        assertThat(gate.requestHash(invocation))
                .isEqualTo("448a1840a205829a8cd1543ebaa1fadceaa465dfca6de8a8eec450f8cf7f65e9");
        var takeover = new OrderGateAuthority.Invocation(invocation.invocationId(), invocation.orderId(),
                invocation.intentId(), invocation.operation(), invocation.commandId(), invocation.targetTransactionId(),
                null, businessHash, invocation.claimToken(), 8, invocation.destinationService());
        assertThat(gate.requestHash(takeover)).isNotEqualTo(gate.requestHash(invocation));
    }

    @Test
    void canonicalizationRejectsDuplicateKeysAndPreservesExactIntegers() throws Exception {
        assertThatThrownBy(() -> CanonicalJson.object(json, "{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class);
        assertThat(CanonicalJson.encode(json.readTree("{\"z\":9007199254740993,\"a\":null}")))
                .isEqualTo("{\"a\":null,\"z\":9007199254740993}");
        assertThatThrownBy(() -> CanonicalJson.encode(json.readTree("{\"a\":1e1}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalJson.encode(json.getNodeFactory().textNode(String.valueOf((char) 0xd800))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
