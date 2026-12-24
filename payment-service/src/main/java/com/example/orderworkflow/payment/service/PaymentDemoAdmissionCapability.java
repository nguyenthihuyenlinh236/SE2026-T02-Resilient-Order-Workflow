package com.example.orderworkflow.payment.service;

import java.util.UUID;

/**
 * Immutable admission boundary for an isolated interactive demo.
 * Not an Order authority grant and not permission to execute Capture.
 */
record PaymentDemoAdmissionCapability(
        UUID sessionId,
        String principalId,
        int maxAttempts) {

    PaymentDemoAdmissionCapability {
        if (sessionId == null
                || principalId == null
                || !principalId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                || maxAttempts < 1
                || maxAttempts > 100) {
            throw new IllegalArgumentException(
                    "Invalid isolated Payment demo capability");
        }
    }

    boolean permitsPrincipal(String verifiedPrincipalId) {
        return principalId.equals(verifiedPrincipalId);
    }
}
