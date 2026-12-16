package com.example.orderworkflow.payment.service;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Validates the complete Order authority response before creating a local Capture grant. */
final class CaptureAttemptBinding {
    private static final Logger LOG = LoggerFactory.getLogger(CaptureAttemptBinding.class);

    private CaptureAttemptBinding() {}

    static CanonicalCaptureService.VerifiedAttempt verify(CanonicalCaptureCommand command, byte[] response) {
        var expected = Map.of(
                "intentId", command.intentId().toString(),
                "commandId", command.commandId().toString(),
                "obligationId", command.obligationId().toString(),
                "attemptId", command.attemptId().toString(),
                "orderId", command.orderId(),
                "ownerPrincipalId", command.ownerPrincipalId(),
                "payloadHash", command.payloadHash());
        final com.fasterxml.jackson.databind.JsonNode body;
        try {
            body = CanonicalCaptureCommand.readObject(response);
        } catch (PaymentException malformed) {
            throw mismatch(command);
        }
        var ordinal = body.path("ordinal");
        if (body.size() != expected.size() + 1 || !ordinal.isIntegralNumber() || !ordinal.canConvertToInt()
                || ordinal.intValue() < 1 || expected.entrySet().stream().anyMatch(
                        field -> !field.getValue().equals(body.path(field.getKey()).textValue()))) {
            throw mismatch(command);
        }
        return new CanonicalCaptureService.VerifiedAttempt(command.ownerPrincipalId(), command.payloadHash(),
                ordinal.intValue());
    }

    private static PaymentException mismatch(CanonicalCaptureCommand command) {
        LOG.warn("event=capture_attempt_authority_integrity_failure commandId={} intentId={}",
                command.commandId(), command.intentId());
        return new PaymentException(503, "SERVICE_UNAVAILABLE", "Capture Attempt authority could not be verified");
    }
}
