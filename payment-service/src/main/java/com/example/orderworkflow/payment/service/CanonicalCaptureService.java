package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Internal Capture transaction. No HTTP endpoint supplies a grant in this checkpoint. */
@Service
public class CanonicalCaptureService {
    /**
     * Order authority supplied by a test fixture in the Capture domain/query checkpoint.
     * The Forward Payment Gate integration (#56) must verify the Order Attempt authority
     * and bind an ACCEPTED invocation to the same locked Payment transaction before a new effect.
     */
    public record VerifiedCapture(String principalId, String payloadHash, int ordinal, Invocation invocation) {}

    private final PaymentEffectRepository effects;
    private final CanonicalCaptureReplayRepository journal;

    public CanonicalCaptureService(PaymentEffectRepository effects, CanonicalCaptureReplayRepository journal) {
        this.effects = effects;
        this.journal = journal;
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
        effects.prepareCapture(command, grant.principalId(), grant.payloadHash(), grant.ordinal(), grant.invocation());
        effects.postCapture(command.orderId(), command.obligationId(), grant.principalId(), command.attemptId(),
                grant.invocation());
        return journal.replay(command, grant.principalId())
                .orElseThrow(() -> new IllegalStateException("Capture did not produce a final journal snapshot"));
    }
}
