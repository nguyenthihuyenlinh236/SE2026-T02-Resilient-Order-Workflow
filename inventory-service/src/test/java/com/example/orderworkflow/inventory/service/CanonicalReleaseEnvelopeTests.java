package com.example.orderworkflow.inventory.service;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CanonicalReleaseEnvelopeTests {
    private static final String COMMAND =
            "00000002-0000-4000-8000-000000000002";
    private static final String KEY =
            "inventory:release:ORD-001:RSV-001:v1";
    private static final String HASH =
            "56ce2aff0117ca57553f137e824e47aec36171765fde607f6855b9f42ba1d9a5";

    private String body() {
        return """
                {
                  "orderId":"ORD-001",
                  "commandId":"00000002-0000-4000-8000-000000000002",
                  "correlationId":"corr-ord-001",
                  "intentId":"00000001-0000-4000-8000-000000000002",
                  "claimToken":"00000005-0000-4000-8000-000000000002",
                  "generation":4,
                  "payloadHash":"%s"
                }
                """.formatted(HASH);
    }

    private ForwardInventoryEnvelope.Release validate(String body) {
        return ForwardInventoryEnvelope.validateRelease(
                body.getBytes(StandardCharsets.UTF_8),
                COMMAND, "corr-ord-001", KEY, "RSV-001");
    }

    @Test
    void matchesApi14GoldenVector() {
        var result = validate(body());
        assertThat(result.identity().operation()).isEqualTo("RELEASE");
        assertThat(result.identity().hash()).isEqualTo(HASH);
        assertThat(result.identity().key()).isEqualTo(KEY);
        assertThat(result.identity().hashVersion()).isEqualTo("canonical-v1");
        assertThat(result.identity().reservationId()).isEqualTo("RSV-001");
        assertThat(result.fence().generation()).isEqualTo(4);
    }

    @Test
    void takeoverPreservesBusinessIdentity() {
        var first = validate(body());
        var second = validate(body()
                .replace("00000005-0000-4000-8000-000000000002",
                         "00000005-0000-4000-8000-000000000005")
                .replace("\"generation\":4", "\"generation\":8"));

        assertThat(second.identity()).isEqualTo(first.identity());
        assertThat(second.fence().generation()).isEqualTo(8);
        assertThat(second.fence().claimToken())
                .isNotEqualTo(first.fence().claimToken());
    }

    @Test
    void rejectsWrongHash() {
        assertThatThrownBy(() -> validate(body().replace(HASH, "0".repeat(64))))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code()).isEqualTo("INVALID_PAYLOAD_HASH"));
    }

    @Test
    void rejectsHeaderBodyMismatch() {
        assertThatThrownBy(() -> validate(body().replace(
                "corr-ord-001", "wrong-correlation")))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code()).isEqualTo("HEADER_BODY_MISMATCH"));
    }

    @Test
    void rejectsReservationIdInBody() {
        assertThatThrownBy(() -> validate(body().replace(
                "\"orderId\":\"ORD-001\",",
                "\"orderId\":\"ORD-001\",\"reservationId\":\"RSV-001\",")))
                .isInstanceOf(InventoryException.class);
    }

    @Test
    void rejectsDuplicateFields() {
        assertThatThrownBy(() -> validate(body().replace(
                "\"generation\":4,", "\"generation\":4,\"generation\":8,")))
                .isInstanceOf(InventoryException.class);
    }

    @Test
    void rejectsNonPositiveGeneration() {
        assertThatThrownBy(() -> validate(body().replace(
                "\"generation\":4", "\"generation\":0")))
                .isInstanceOf(InventoryException.class);
    }

    @Test
    void rejectsTrailingJson() {
        assertThatThrownBy(() -> validate(body() + "{}"))
                .isInstanceOf(InventoryException.class);
    }

    @Test
    void rejectsWrongKey() {
        assertThatThrownBy(() -> ForwardInventoryEnvelope.validateRelease(
                body().getBytes(StandardCharsets.UTF_8),
                COMMAND, "corr-ord-001", KEY + "-wrong", "RSV-001"))
                .isInstanceOf(InventoryException.class);
    }
}
