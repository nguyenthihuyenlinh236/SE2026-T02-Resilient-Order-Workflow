package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentDemoAdmissionCapabilityTests {

    private final UUID session = UUID.randomUUID();

    @Test
    void bindsExactlyOnePrincipal() {
        var capability = new PaymentDemoAdmissionCapability(
                session, "demo-user", 10);

        assertThat(capability.sessionId()).isEqualTo(session);
        assertThat(capability.maxAttempts()).isEqualTo(10);
        assertThat(capability.permitsPrincipal("demo-user")).isTrue();
        assertThat(capability.permitsPrincipal("other-user")).isFalse();
        assertThat(capability.permitsPrincipal("DEMO-USER")).isFalse();
        assertThat(capability.permitsPrincipal(null)).isFalse();
    }

    @Test
    void rejectsMissingSession() {
        assertThatThrownBy(() ->
                new PaymentDemoAdmissionCapability(null, "demo-user", 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnboundedOrInvalidAttemptLimits() {
        for (int limit : new int[]{-1, 0, 101, Integer.MAX_VALUE}) {
            assertThatThrownBy(() ->
                    new PaymentDemoAdmissionCapability(session, "demo-user", limit))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsWildcardAndInvalidPrincipals() {
        for (String principal : new String[]{
                null, "", " ", "*", "demo-*", "demo:user", " demo-user"}) {
            assertThatThrownBy(() ->
                    new PaymentDemoAdmissionCapability(session, principal, 10))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
