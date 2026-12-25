package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;

/** AC-07.4: only the owner outcome is injected, after the real transaction has accepted the Gate. */
public class FailedRefundTransaction extends RefundTransaction {

    public FailedRefundTransaction(PaymentEffectRepository effects, RefundCaptureBindingRepository bindings,
            RefundReplayRepository replay, PaymentOrderGateClient gate) {
        super(effects, bindings, replay, gate);
    }

    @Override
    void postOutcome(CanonicalRefundIdentity identity, RefundCaptureBindingRepository.Binding binding,
            String refundId, PaymentEffectRepository.Invocation invocation) {
        effects.recordRejectedRefund(identity.orderId(), binding.obligationId(), binding.ownerPrincipalId(),
                refundId, invocation, "VERIFIED_FAILURE");
    }
}
