package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Exact historical lookup only. A missing or incomplete binding never authorizes an effect. */
@Repository
public class RefundReplayRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public RefundReplayRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Owner and successful Capture references must come from trusted records, not the Refund body. */
    @Transactional(readOnly = true)
    public JsonNode findExactFinal(CanonicalRefundIdentity identity, String verifiedOwner,
            UUID obligationId, UUID successfulAttemptId) {
        if (verifiedOwner == null || verifiedOwner.isBlank() || obligationId == null || successfulAttemptId == null) {
            throw unbound();
        }
        // One statement keeps the financial binding and the immutable response on the same snapshot.
        return jdbc.query("""
                SELECT j.response_snapshot::text
                FROM refund_obligations r
                JOIN payment_obligations o ON o.obligation_id = r.obligation_id
                    AND o.successful_attempt_id = r.successful_attempt_id
                JOIN mock_accounts m ON m.account_id = o.account_id AND m.principal_id = o.owner_principal_id
                    AND m.currency = r.currency
                JOIN payment_attempts a ON a.obligation_id = o.obligation_id AND a.attempt_id = o.successful_attempt_id
                JOIN payment_ledger l ON l.obligation_id = o.obligation_id AND l.attempt_id = a.attempt_id
                    AND l.account_id = o.account_id AND l.direction = 'DEBIT' AND l.source_status = 'SUCCEEDED'
                    AND l.amount = r.amount AND l.currency = r.currency
                JOIN operation_journal j ON j.idempotency_key = r.idempotency_key AND j.operation = 'REFUND'
                    AND j.command_id = r.command_id AND j.intent_id = r.intent_id
                    AND j.request_hash = r.payload_hash AND j.hash_schema_version = r.hash_schema_version
                    AND j.final_status = r.status
                    AND j.owner_service = 'payment-service'
                WHERE o.order_id = ? AND o.owner_principal_id = ? AND o.obligation_id = ?
                    AND a.attempt_id = ? AND a.payment_id = ? AND a.status = 'SUCCEEDED' AND a.debit_evidence = 'POSTED'
                    AND r.status IN ('SUCCEEDED','FAILED') AND r.hash_schema_version = 'canonical-v1'
                    AND (r.status = 'FAILED' OR EXISTS (
                        SELECT 1 FROM payment_ledger credit WHERE credit.refund_id = r.refund_id
                          AND credit.obligation_id = r.obligation_id AND credit.direction = 'CREDIT'
                          AND credit.account_id=o.account_id AND credit.amount=r.amount AND credit.currency=r.currency
                          AND credit.operation_key = r.idempotency_key AND credit.status = 'POSTED'))
                    AND r.idempotency_key = ? AND r.command_id = ? AND r.intent_id = ?
                    AND r.payload_hash = ? AND r.reason = ?
                    AND j.response_snapshot = jsonb_build_object(
                        'refundId', r.refund_id, 'paymentId', a.payment_id, 'orderId', o.order_id,
                        'status', r.status, 'idempotencyKey', r.idempotency_key, 'reason', r.reason,
                        'amount', r.amount::text, 'currency', r.currency,
                        'createdAt', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                        'refundedAt', CASE WHEN r.status = 'SUCCEEDED' THEN
                            to_char(r.completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END)
                """, (rs, row) -> {
            try {
                return json.readTree(rs.getString(1));
            } catch (JsonProcessingException e) {
                throw unbound();
            }
        }, identity.orderId(), verifiedOwner, obligationId, successfulAttemptId, identity.paymentId(),
                identity.idempotencyKey(), identity.commandId(), identity.intentId(), identity.payloadHash(),
                identity.reason().name()).stream().findFirst().orElseThrow(RefundReplayRepository::unbound);
    }

    /**
     * Absence is not authorization. The runtime must repeat this
     * classification under the destination writer locks before Gate.
     */
    @Transactional(readOnly = true)
    public Optional<JsonNode> findReplay(
            CanonicalRefundIdentity identity,
            RefundCaptureBindingRepository.Binding binding) {

        if (binding == null) {
            throw unbound();
        }

        Integer count = jdbc.queryForObject("""
                SELECT count(*)
                FROM refund_obligations
                WHERE obligation_id = ?
                   OR successful_attempt_id = ?
                   OR idempotency_key = ?
                   OR command_id = ?
                   OR intent_id = ?
                """, Integer.class,
                binding.obligationId(),
                binding.successfulAttemptId(),
                identity.idempotencyKey(),
                identity.commandId(),
                identity.intentId());

        if (count == null || count > 1) {
            throw unbound();
        }

        if (count == 0) {
            return Optional.empty();
        }

        return Optional.of(findExactFinal(
                identity,
                binding.ownerPrincipalId(),
                binding.obligationId(),
                binding.successfulAttemptId()));
    }

    private static PaymentException unbound() {
        return new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "No matching canonical final Refund snapshot");
    }
}
