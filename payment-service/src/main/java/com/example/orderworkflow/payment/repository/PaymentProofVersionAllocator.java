package com.example.orderworkflow.payment.repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Shared version allocation for Payment proof streams.
 * The caller must hold the matching Obligation lock through commit.
 */
final class PaymentProofVersionAllocator {

    private PaymentProofVersionAllocator() {}

    static BigInteger nextRefund(
            JdbcTemplate jdbc,
            UUID intentId,
            UUID commandId,
            UUID attemptId,
            UUID obligationId) {

        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund proof allocation requires a transaction");
        }

        var binding = jdbc.queryForList("""
                SELECT a.intent_id, a.command_id
                FROM refund_obligations r
                JOIN payment_attempts a
                  ON a.attempt_id = r.successful_attempt_id
                 AND a.obligation_id = r.obligation_id
                JOIN payment_obligations o
                  ON o.obligation_id = r.obligation_id
                 AND o.successful_attempt_id = a.attempt_id
                WHERE r.intent_id = ? AND r.command_id = ?
                  AND r.successful_attempt_id = ?
                  AND r.obligation_id = ?
                  AND r.hash_schema_version = 'canonical-v1'
                  AND a.status = 'SUCCEEDED'
                  AND a.debit_evidence = 'POSTED'
                """, intentId, commandId, attemptId, obligationId);

        if (binding.size() != 1) {
            throw new IllegalStateException("Refund proof binding mismatch");
        }

        var captureProof = jdbc.queryForList("""
                SELECT p.evidence_id
                FROM payment_journal_proof_history p
                JOIN operation_journal j
                  ON j.journal_id = p.journal_id
                 AND j.command_id = p.command_id
                 AND j.intent_id = p.intent_id
                 AND j.operation = p.operation
                JOIN payment_attempts a
                  ON a.attempt_id = p.attempt_id
                 AND a.command_id = p.command_id
                 AND a.intent_id = p.intent_id
                JOIN payment_proof_versions v
                  ON v.intent_id = p.intent_id
                 AND v.command_id = p.command_id
                 AND v.attempt_id = p.attempt_id
                 AND v.resource_version = p.resource_version
                 AND v.evidence_id = p.evidence_id
                WHERE a.attempt_id = ?
                  AND a.obligation_id = ?
                  AND p.operation = 'CAPTURE'
                  AND j.owner_service = 'payment-service'
                  AND j.final_status = 'SUCCEEDED'
                  AND j.hash_schema_version = 'canonical-v1'
                  AND j.request_hash = a.payload_hash
                  AND j.idempotency_key = a.idempotency_key
                  AND p.observed_at = j.completed_at
                  AND j.response_snapshot->>'attemptId' = a.attempt_id::text
                  AND j.response_snapshot->>'paymentId' = a.payment_id
                  AND j.response_snapshot->>'status' = 'SUCCEEDED'
                  AND j.response_snapshot->>'debitEvidence' = 'POSTED'
                  AND a.status = 'SUCCEEDED'
                  AND a.debit_evidence = 'POSTED'
                """, attemptId, obligationId);

        if (captureProof.size() != 1) {
            throw new IllegalStateException("Refund requires matching successful Capture proof");
        }

        UUID captureIntent = (UUID) binding.get(0).get("intent_id");
        UUID captureCommand = (UUID) binding.get(0).get("command_id");

        if (captureIntent == null || captureCommand == null
                || intentId.equals(captureIntent)
                || commandId.equals(captureCommand)) {
            throw new IllegalStateException("Refund and Capture identities must be distinct");
        }

        var prior = jdbc.queryForList("""
                SELECT intent_id, command_id, attempt_id, resource_version
                FROM payment_proof_versions
                WHERE attempt_id = ? OR intent_id IN (?, ?)
                   OR command_id IN (?, ?)
                ORDER BY resource_version DESC
                """, attemptId, intentId, captureIntent, commandId, captureCommand);

        for (var row : prior) {
            boolean capture = captureIntent.equals(row.get("intent_id"))
                    && captureCommand.equals(row.get("command_id"));

            if (!attemptId.equals(row.get("attempt_id")) || !capture) {
                throw new IllegalStateException("Refund proof stream identity mismatch");
            }
        }

        if (prior.isEmpty()) {
            throw new IllegalStateException("Refund requires historical Capture proof");
        }

        return ((BigDecimal) prior.get(0).get("resource_version"))
                .toBigIntegerExact().add(BigInteger.ONE);
    }

    static BigInteger next(
            JdbcTemplate jdbc,
            UUID intentId,
            UUID commandId,
            UUID attemptId,
            String mismatchMessage) {

        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Proof allocation requires a transaction");
        }

        var prior = jdbc.queryForList("""
                SELECT intent_id, command_id, attempt_id, resource_version
                FROM payment_proof_versions
                WHERE intent_id = ? OR attempt_id = ?
                ORDER BY resource_version DESC
                """, intentId, attemptId);

        for (var row : prior) {
            boolean sameCapture = intentId.equals(row.get("intent_id"))
                    && commandId.equals(row.get("command_id"));

            if (!attemptId.equals(row.get("attempt_id"))
                    || (!sameCapture && !isBoundRefund(
                            jdbc, intentId, commandId, attemptId,
                            (UUID) row.get("intent_id"),
                            (UUID) row.get("command_id"),
                            (BigDecimal) row.get("resource_version")))) {
                throw new IllegalStateException(mismatchMessage);
            }
        }

        return prior.isEmpty() ? BigInteger.ONE
                : ((BigDecimal) prior.get(0).get("resource_version"))
                        .toBigIntegerExact().add(BigInteger.ONE);
    }

    private static boolean isBoundRefund(
            JdbcTemplate jdbc,
            UUID captureIntent,
            UUID captureCommand,
            UUID attemptId,
            UUID refundIntent,
            UUID refundCommand,
            BigDecimal version) {

        if (captureIntent.equals(refundIntent)
                || captureCommand.equals(refundCommand)) {
            return false;
        }

        Integer count = jdbc.queryForObject("""
                SELECT count(*)
                FROM payment_journal_proof_history p
                JOIN payment_proof_versions v
                  ON v.evidence_id = p.evidence_id
                 AND v.intent_id = p.intent_id
                 AND v.command_id = p.command_id
                 AND v.attempt_id = p.attempt_id
                 AND v.resource_version = p.resource_version
                JOIN operation_journal j
                  ON j.journal_id = p.journal_id
                 AND j.intent_id = p.intent_id
                 AND j.command_id = p.command_id
                 AND j.operation = p.operation
                JOIN refund_obligations r
                  ON r.intent_id = p.intent_id
                 AND r.command_id = p.command_id
                 AND r.successful_attempt_id = p.attempt_id
                JOIN payment_attempts a
                  ON a.attempt_id = r.successful_attempt_id
                 AND a.obligation_id = r.obligation_id
                JOIN payment_obligations o
                  ON o.obligation_id = r.obligation_id
                 AND o.successful_attempt_id = a.attempt_id
                WHERE p.operation = 'REFUND'
                  AND p.attempt_id = ?
                  AND p.intent_id = ?
                  AND p.command_id = ?
                  AND p.resource_version = ?
                  AND a.intent_id = ?
                  AND a.command_id = ?
                  AND a.status = 'SUCCEEDED'
                  AND a.debit_evidence = 'POSTED'
                  AND r.hash_schema_version = 'canonical-v1'
                  AND j.hash_schema_version = 'canonical-v1'
                  AND j.owner_service = 'payment-service'
                  AND j.final_status IN ('SUCCEEDED', 'FAILED')
                  AND j.final_status = r.status
                  AND p.observed_at = j.completed_at
                  AND j.response_snapshot->>'refundId' = r.refund_id
                  AND j.response_snapshot->>'paymentId' = a.payment_id
                  AND p.result->>'refundId' = r.refund_id
                  AND p.result->>'paymentId' = a.payment_id
                """, Integer.class, attemptId, refundIntent,
                refundCommand, version, captureIntent, captureCommand);

        return Integer.valueOf(1).equals(count);
    }
}
