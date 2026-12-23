package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.PaymentException;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Resolves Refund authority from committed local Capture state. */
@Repository
public class RefundCaptureBindingRepository {

    private final JdbcTemplate jdbc;

    public RefundCaptureBindingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Binding(
            UUID obligationId,
            UUID successfulAttemptId,
            String ownerPrincipalId,
            BigDecimal amount,
            String currency) {}

    @Transactional(readOnly = true)
    public Binding requireBinding(CanonicalRefundIdentity identity) {
        var rows = jdbc.query("""
                SELECT o.obligation_id, a.attempt_id,
                       o.owner_principal_id, o.amount, o.currency,
                       p.intent_id, p.command_id, p.evidence_id, p.resource_version,
                       p.observed_at, p.evidence_hash, a.payload_hash
                FROM payment_obligations o
                JOIN mock_accounts m
                  ON m.account_id = o.account_id
                 AND m.principal_id = o.owner_principal_id
                 AND m.currency = o.currency
                JOIN payment_attempts a
                  ON a.obligation_id = o.obligation_id
                 AND a.attempt_id = o.successful_attempt_id
                JOIN payment_ledger l
                  ON l.obligation_id = o.obligation_id
                 AND l.attempt_id = a.attempt_id
                 AND l.account_id = o.account_id
                 AND l.amount = o.amount
                 AND l.currency = o.currency
                JOIN operation_journal j ON j.operation='CAPTURE' AND j.owner_service='payment-service'
                  AND j.command_id=a.command_id AND j.intent_id=a.intent_id
                  AND j.idempotency_key=a.idempotency_key AND j.request_hash=a.payload_hash
                  AND j.hash_schema_version=a.hash_schema_version AND j.final_status=a.status
                  AND j.completed_at=a.completed_at
                  AND j.response_snapshot->>'orderId'=o.order_id
                  AND j.response_snapshot->>'paymentId'=a.payment_id
                  AND j.response_snapshot->>'attemptId'=a.attempt_id::text
                  AND j.response_snapshot->>'commandId'=a.command_id::text
                  AND j.response_snapshot->>'obligationId'=o.obligation_id::text
                  AND j.response_snapshot->>'idempotencyKey'=a.idempotency_key
                  AND j.response_snapshot->>'amount'=a.amount::text
                  AND j.response_snapshot->>'currency'=a.currency
                  AND j.response_snapshot->>'status'=a.status
                  AND j.response_snapshot->>'debitEvidence'=a.debit_evidence
                  AND j.response_snapshot->'reasonCode'='null'::jsonb
                  AND j.response_snapshot->'retryable'='false'::jsonb
                JOIN payment_journal_proof_history p ON p.journal_id=j.journal_id
                  AND p.operation=j.operation AND p.command_id=j.command_id AND p.intent_id=j.intent_id
                  AND p.attempt_id=a.attempt_id AND p.observed_at=j.completed_at
                  AND p.result=jsonb_build_object('paymentId',a.payment_id,'debitEvidence','POSTED','retryable',false)
                JOIN payment_proof_versions v ON v.intent_id=p.intent_id AND v.command_id=p.command_id
                  AND v.attempt_id=p.attempt_id AND v.resource_version=p.resource_version AND v.evidence_id=p.evidence_id
                WHERE o.order_id = ?
                  AND a.payment_id = ?
                  AND o.status = 'ACTIVE'
                  AND a.status = 'SUCCEEDED'
                  AND a.debit_evidence = 'POSTED'
                  AND a.hash_schema_version = 'canonical-v1'
                  AND a.amount = o.amount
                  AND a.currency = o.currency
                  AND l.direction = 'DEBIT'
                  AND l.source_status = 'SUCCEEDED' AND l.status='POSTED'
                  AND l.operation_key=a.idempotency_key
                  AND a.idempotency_key='payment:capture:' || o.obligation_id || ':' || a.attempt_id || ':v1'
                """, (rs, row) -> {
                    var fields = PaymentEffectRepository.captureEvidenceFields(java.util.Map.of(
                            "order_id", identity.orderId(), "payment_id", identity.paymentId(),
                            "amount", rs.getString("amount"), "currency", rs.getString("currency"),
                            "final_status", "SUCCEEDED"), rs.getObject("intent_id", UUID.class),
                            rs.getObject("command_id", UUID.class), rs.getObject("attempt_id", UUID.class),
                            rs.getString("evidence_id"), rs.getBigDecimal("resource_version").toBigIntegerExact(),
                            rs.getTimestamp("observed_at"), rs.getString("payload_hash"));
                    if (!PaymentEffectRepository.captureEvidenceHash(fields).equals(rs.getString("evidence_hash"))) {
                        throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Invalid historical Capture proof");
                    }
                    return new Binding(
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), rs.getBigDecimal(4), rs.getString(5));
                },
                identity.orderId(), identity.paymentId());

        if (rows.size() != 1) {
            throw new PaymentException(
                    404, "PAYMENT_NOT_FOUND",
                    "Matching successful Capture was not found");
        }

        return rows.get(0);
    }
}
