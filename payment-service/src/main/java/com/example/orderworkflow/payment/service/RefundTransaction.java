package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository;
import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository.Binding;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefundTransaction {
    final PaymentEffectRepository effects;
    private final RefundCaptureBindingRepository bindings;
    private final RefundReplayRepository replay;
    private final PaymentOrderGateClient gate;

    public RefundTransaction(PaymentEffectRepository effects, RefundCaptureBindingRepository bindings,
            RefundReplayRepository replay, PaymentOrderGateClient gate) {
        this.effects = effects;
        this.bindings = bindings;
        this.replay = replay;
        this.gate = gate;
    }

    @Transactional(timeoutString = "${payment.refund.transaction-timeout-seconds:5}")
    public JsonNode execute(CanonicalRefundCommand command, Binding expected) {
        var identity = command.identity();
        var locked = effects.lockVerifiedRefund(identity, expected.obligationId(), expected.ownerPrincipalId());
        var binding = bindings.requireBinding(identity);
        if (!binding.equals(expected) || !locked.successfulAttemptId().equals(binding.successfulAttemptId())) {
            throw new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Capture binding changed");
        }
        var stored = replay.findReplay(identity, binding);
        if (stored.isPresent()) return stored.get();
        if (!effects.deliveryEnabled(identity.orderId(), binding.successfulAttemptId())) {
            throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Refund delivery is unavailable");
        }
        var prepared = effects.prepareRefund(identity, binding.obligationId(), binding.ownerPrincipalId());
        if (prepared.replay()) throw new IllegalStateException("Inconsistent Refund replay");
        var decision = gate.requireRefundAccepted(command, binding.successfulAttemptId());
        var invocation = new PaymentEffectRepository.Invocation(identity.commandId(), identity.intentId(),
                decision.targetTransactionId().toString(), decision.generation());
        postOutcome(identity, binding, prepared.refundId(), invocation);
        effects.saveRefundProof(identity, binding.obligationId(), binding.successfulAttemptId(), invocation);
        effects.enqueueRefundEvidence(identity, binding.successfulAttemptId(), command.correlationId());
        return replay.findExactFinal(identity, binding.ownerPrincipalId(), binding.obligationId(),
                binding.successfulAttemptId());
    }

    void postOutcome(CanonicalRefundIdentity identity, Binding binding, String refundId,
            PaymentEffectRepository.Invocation invocation) {
        effects.postRefund(identity.orderId(), binding.obligationId(), binding.ownerPrincipalId(), refundId, invocation);
    }
}
