package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class CanonicalRefundIdentityTests {
    @Test
    void matchesPublishedRefundDigestAndKeepsTheKeyWhenThePayloadChanges() {
        var intent = UUID.fromString("00000001-0000-4000-8000-000000000005");
        var command = UUID.fromString("00000002-0000-4000-8000-000000000005");
        var expiry = new CanonicalRefundIdentity("ORD-001", "PAY-001",
                CanonicalRefundIdentity.Reason.ORDER_EXPIRED, intent, command);
        var failure = new CanonicalRefundIdentity("ORD-001", "PAY-001",
                CanonicalRefundIdentity.Reason.ORDER_FAILED, intent, command);

        assertThat(expiry.idempotencyKey()).isEqualTo("payment:refund:ORD-001:PAY-001:v1");
        assertThat(expiry.payloadHash()).isEqualTo("7bb22115ebbc51ee6344bffa76e1b293b5df19f144605eec4b2c902bccc64906");
        assertThat(failure.idempotencyKey()).isEqualTo(expiry.idempotencyKey());
        assertThat(failure.payloadHash()).isNotEqualTo(expiry.payloadHash());
    }
}
