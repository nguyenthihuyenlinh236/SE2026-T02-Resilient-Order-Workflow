package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Internal Capture transaction. No HTTP endpoint supplies a grant in this checkpoint. */
@Service
public class CanonicalCaptureService {
    /** Domain/query fixture grant with an already supplied invocation. */
    public record VerifiedCapture(String principalId, String payloadHash, int ordinal, Invocation invocation) {}

    /** Trusted Attempt binding supplied by the D1 fixture until Order Attempt authority is integrated. */
    public record VerifiedAttempt(String principalId, String payloadHash, int ordinal) {}

    private final PaymentEffectRepository effects;
    private final CanonicalCaptureReplayRepository journal;
    private final PaymentOrderGateClient gate;

    public CanonicalCaptureService(PaymentEffectRepository effects, CanonicalCaptureReplayRepository journal,
            PaymentOrderGateClient gate) {
        this.effects = effects;
        this.journal = journal;
        this.gate = gate;
    }

    /** Forward Capture entry point for an independently verified Attempt binding. */
    @Transactional
    public JsonNode captureWithGate(CanonicalCaptureCommand command, VerifiedAttempt grant) {
        return captureWithGate(command, grant, null);
    }

    JsonNode captureWithGate(CanonicalCaptureCommand command, VerifiedAttempt grant, CaptureAttemptBudget budget) {
        return captureWithGate(command, grant, budget, null);
    }

    JsonNode captureWithGate(
            CanonicalCaptureCommand command, VerifiedAttempt grant,
            CaptureAttemptBudget budget, PaymentDemoAdmissionCapability demo) {
        if (demo != null && (grant == null
                || !demo.permitsPrincipal(grant.principalId())
                || !demo.permitsPrincipal(command.ownerPrincipalId())
                || !org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive())) {
            throw new PaymentException(409, "GATE_DENIED",
                    "Capture does not match isolated demo capability");
        }
        if (grant == null || grant.ordinal() < 1
                || !command.ownerPrincipalId().equals(grant.principalId())
                || !command.payloadHash().equals(grant.payloadHash())) {
            throw new PaymentException(409, "GATE_DENIED", "Capture does not match the verified Order Attempt");
        }
        effects.lockCaptureWriter(command.orderId(), grant.principalId());
        var saved = demo == null
                ? journal.findReplay(command, grant.principalId())
                : journal.replayForDemo(command, demo.sessionId(),
                        demo.principalId(), demo.maxAttempts());
        if (saved.isPresent()) return saved.get();

        effects.lockCaptureForGate(command, grant.principalId(), grant.payloadHash(), grant.ordinal());

        int admissionSlot = demo == null ? 0 : effects.lockDemoAdmissionSlot(
                demo.sessionId(), demo.principalId(), demo.maxAttempts(),
                command, grant.principalId());

        UUID invocationId = UUID.randomUUID();
        UUID targetTransactionId = UUID.randomUUID();
        if (budget == null) {
            gate.requireAccepted(command, invocationId, targetTransactionId);
        } else {
            budget.finishPhase();
            var gateTime = budget.beginGate();
            try {
                gate.requireAccepted(command, invocationId, targetTransactionId, gateTime);
            } finally {
                budget.reportPhase();
            }
            budget.finishPhase();
            budget.beginEffect();
        }
        var accepted = new Invocation(command.commandId(), command.intentId(), targetTransactionId.toString(),
                command.generation());
        var result = applyCapture(command, grant.principalId(), grant.payloadHash(), grant.ordinal(), accepted);
        effects.saveCaptureProof(command, accepted);

        if (demo != null) {
            effects.persistDemoCaptureAdmission(
                    demo.sessionId(), demo.principalId(), demo.maxAttempts(),
                    admissionSlot, command, grant.ordinal(), accepted);

            effects.enqueueDemoCaptureEvidence(
                    demo.sessionId(), demo.principalId(), demo.maxAttempts(),
                    admissionSlot, command, accepted);
        }

        if (budget != null) budget.finishPhase();
        return result;
    }

    void boundCommit() {
        effects.boundCaptureCommit();
    }

    /** The grant and accepted invocation are supplied by trusted authority, never by the Capture body. */
    @Transactional
    public JsonNode capture(CanonicalCaptureCommand command, VerifiedCapture grant) {
        if (grant == null || grant.invocation() == null || grant.ordinal() < 1
                || !command.ownerPrincipalId().equals(grant.principalId())
                || !command.payloadHash().equals(grant.payloadHash())
                || !command.commandId().equals(grant.invocation().commandId())
                || !command.intentId().equals(grant.invocation().intentId())
                || command.generation() != grant.invocation().generation()) {
            throw new PaymentException(409, "GATE_DENIED", "Capture does not match the verified Order grant");
        }
        effects.lockCaptureWriter(command.orderId(), grant.principalId());
        // Check the immutable result under the same account lock as preparation and debit.
        var saved = journal.findReplay(command, grant.principalId());
        if (saved.isPresent()) return saved.get();
        return applyCapture(command, grant.principalId(), grant.payloadHash(), grant.ordinal(), grant.invocation());
    }

    private JsonNode applyCapture(CanonicalCaptureCommand command, String principal, String hash, int ordinal,
            Invocation accepted) {
        effects.prepareCapture(command, principal, hash, ordinal, accepted);
        effects.postCapture(command.orderId(), command.obligationId(), principal, command.attemptId(), accepted);
        return journal.replay(command, principal)
                .orElseThrow(() -> new IllegalStateException("Capture did not produce a final journal snapshot"));
    }
}
