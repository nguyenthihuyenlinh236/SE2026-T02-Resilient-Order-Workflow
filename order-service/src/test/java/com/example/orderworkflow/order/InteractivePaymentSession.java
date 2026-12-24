package com.example.orderworkflow.order;

import java.util.Map;
import java.util.UUID;

record InteractivePaymentSession(
        UUID sessionId,
        String principalId,
        int maxAttempts) {

    static final String OWNER = "forward-fixture-owner";
    static final int ATTEMPT_LIMIT = 3;

    InteractivePaymentSession {
        if (sessionId == null
                || !OWNER.equals(principalId)
                || maxAttempts != ATTEMPT_LIMIT) {
            throw new IllegalArgumentException(
                    "Invalid interactive Payment session");
        }
    }

    static InteractivePaymentSession fresh() {
        return new InteractivePaymentSession(
                UUID.randomUUID(), OWNER, ATTEMPT_LIMIT);
    }

    Map<String, String> options() {
        return options(false);
    }

    Map<String, String> options(boolean resume) {
        return Map.of(
                "ROW_DEMO_PAYMENT_MODE", resume ? "RESUME" : "NEW",
                "ROW_DEMO_PAYMENT_SESSION", sessionId.toString(),
                "PAYMENT_CAPTURE_HTTP_DEMO_ADMISSION_ENABLED", "true",
                "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT", "",
                "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT", ""
        );
    }

    static InteractivePaymentSession read(Map<String, String> env) {
        String value = env.get("ROW_DEMO_PAYMENT_SESSION");

        String mode = env.get("ROW_DEMO_PAYMENT_MODE");

        if (!"NEW".equals(mode) && !"RESUME".equals(mode)) {
            throw new IllegalArgumentException(
                    "Invalid interactive Payment lifecycle");
        }

        if (value == null
                || !"true".equals(env.get(
                    "PAYMENT_CAPTURE_HTTP_DEMO_ADMISSION_ENABLED"))
                || !"".equals(env.get(
                    "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT"))
                || !"".equals(env.get(
                    "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT"))) {
            throw new IllegalArgumentException(
                    "Invalid dynamic Payment configuration");
        }

        UUID id = UUID.fromString(value);

        if (!id.toString().equals(value)) {
            throw new IllegalArgumentException(
                    "Invalid Payment session UUID");
        }

        return new InteractivePaymentSession(
                id, OWNER, ATTEMPT_LIMIT);
    }
}
