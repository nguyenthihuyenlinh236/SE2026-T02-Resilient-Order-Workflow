package com.example.orderworkflow.order;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InteractivePaymentSessionTests {

    @Test
    void freshSessionsAreIndependent() {
        var first = InteractivePaymentSession.fresh();
        var second = InteractivePaymentSession.fresh();

        assertNotEquals(first.sessionId(), second.sessionId());
        assertEquals(3, first.maxAttempts());
        assertEquals("forward-fixture-owner", first.principalId());
    }

    @Test
    void configurationPreservesSession() {
        var session = InteractivePaymentSession.fresh();

        assertEquals(session,
                InteractivePaymentSession.read(session.options()));
    }

    @Test
    void rejectsMissingConfiguration() {
        assertThrows(IllegalArgumentException.class,
                () -> InteractivePaymentSession.read(Map.of()));
    }

    @Test
    void rejectsStaticCohorts() {
        var session = InteractivePaymentSession.fresh();

        for (String key : new String[]{
                "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT",
                "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT"}) {
            var env = new HashMap<>(session.options());
            env.put(key, "ORD-1:" + UUID.randomUUID());

            assertThrows(IllegalArgumentException.class,
                    () -> InteractivePaymentSession.read(env));
        }
    }

    @Test
    void rejectsDisabledDynamicAdmission() {
        var env = new HashMap<>(
                InteractivePaymentSession.fresh().options());

        env.put("PAYMENT_CAPTURE_HTTP_DEMO_ADMISSION_ENABLED", "false");

        assertThrows(IllegalArgumentException.class,
                () -> InteractivePaymentSession.read(env));
    }

    @Test
    void rejectsWrongPrincipal() {
        assertThrows(IllegalArgumentException.class,
                () -> new InteractivePaymentSession(
                        UUID.randomUUID(), "other-owner", 3));
    }

    @Test
    void rejectsUnexpectedAttemptCap() {
        assertThrows(IllegalArgumentException.class,
                () -> new InteractivePaymentSession(
                        UUID.randomUUID(),
                        InteractivePaymentSession.OWNER, 100));
    }

    @Test
    void restartPreservesSession() {
        var session = InteractivePaymentSession.fresh();

        assertEquals("NEW",
                session.options().get("ROW_DEMO_PAYMENT_MODE"));

        assertEquals("RESUME",
                session.options(true).get("ROW_DEMO_PAYMENT_MODE"));

        assertEquals(session,
                InteractivePaymentSession.read(session.options(true)));
    }

    @Test
    void rejectsMissingLifecycle() {
        var env = new HashMap<>(
                InteractivePaymentSession.fresh().options());

        env.remove("ROW_DEMO_PAYMENT_MODE");

        assertThrows(IllegalArgumentException.class,
                () -> InteractivePaymentSession.read(env));
    }

    @Test
    void rejectsUnknownLifecycle() {
        var env = new HashMap<>(
                InteractivePaymentSession.fresh().options());

        env.put("ROW_DEMO_PAYMENT_MODE", "RESET");

        assertThrows(IllegalArgumentException.class,
                () -> InteractivePaymentSession.read(env));
    }
}
