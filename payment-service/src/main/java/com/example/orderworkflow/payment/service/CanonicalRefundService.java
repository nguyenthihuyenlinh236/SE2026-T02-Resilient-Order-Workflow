package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.example.orderworkflow.payment.repository.RefundQueryRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Refund domain transaction for the fixture checkpoint. No HTTP handler supplies a grant. */
@Service
public class CanonicalRefundService {
    public record VerifiedRefund(UUID obligationId, String principalId, String payloadHash, Invocation invocation) {}

    private final PaymentEffectRepository effects;
    private final RefundQueryRepository refunds;

    public CanonicalRefundService(PaymentEffectRepository effects, RefundQueryRepository refunds) {
        this.effects = effects;
        this.refunds = refunds;
    }

    @Transactional
    public RefundQueryRepository.Snapshot refund(CanonicalRefundIdentity identity, VerifiedRefund grant) {
        if (grant == null || grant.obligationId() == null || grant.principalId() == null
                || grant.principalId().isBlank() || grant.invocation() == null
                || !identity.payloadHash().equals(grant.payloadHash())
                || !identity.commandId().equals(grant.invocation().commandId())
                || !identity.intentId().equals(grant.invocation().intentId())) {
            throw new PaymentException(409, "GATE_DENIED", "Refund does not match the verified grant");
        }

        var prepared = effects.prepareRefund(identity, grant.obligationId(), grant.principalId());
        if (!prepared.replay()) {
            effects.postRefund(identity.orderId(), grant.obligationId(), grant.principalId(),
                    prepared.refundId(), grant.invocation());
        }
        return refunds.findByRefundId(prepared.refundId());
    }
}
