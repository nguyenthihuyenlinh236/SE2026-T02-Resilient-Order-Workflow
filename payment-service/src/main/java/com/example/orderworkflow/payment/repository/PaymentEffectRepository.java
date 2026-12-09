package com.example.orderworkflow.payment.repository;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Local persistence primitives for future authenticated handlers after a matching Gate decision. */
@Repository
public class PaymentEffectRepository {
    private final JdbcTemplate jdbc;
    private final PaymentWriteModeRepository mode;

    public PaymentEffectRepository(JdbcTemplate jdbc, PaymentWriteModeRepository mode) {
        this.jdbc = jdbc;
        this.mode = mode;
    }

    public record Invocation(UUID commandId, UUID intentId, String targetTransactionId, long generation) {
        public Invocation {
            if (commandId == null || intentId == null || targetTransactionId == null
                    || targetTransactionId.isBlank() || targetTransactionId.length() > 128 || generation < 1) {
                throw new IllegalArgumentException("Incomplete Payment invocation identity");
            }
        }
    }

    private record Account(String id, String currency) {}
    private record Obligation(String accountId, BigDecimal amount, String currency, UUID successfulAttempt) {}

    /** Hold the local transaction open across the caller's Gate check before invoking a write primitive. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCaptureAttempt(String orderId, UUID obligationId, String verifiedPrincipalId, UUID attemptId) {
        lockActiveObligation(orderId, obligationId, verifiedPrincipalId);
        lockAttempt(obligationId, attemptId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockRefund(String orderId, UUID obligationId, String verifiedPrincipalId, String refundId,
            Invocation invocation) {
        var obligation = lockActiveObligation(orderId, obligationId, verifiedPrincipalId);
        lockRefundScope(obligationId, obligation, refundId, invocation);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public String postCapture(String orderId, UUID obligationId, String verifiedPrincipalId, UUID attemptId,
            Invocation invocation) {
        var obligation = lockActiveObligation(orderId, obligationId, verifiedPrincipalId);
        String key = jdbc.queryForList("""
                SELECT idempotency_key FROM payment_attempts
                WHERE obligation_id = ? AND attempt_id = ? AND command_id = ? AND intent_id = ?
                  AND status = 'IN_PROGRESS' FOR UPDATE
                """, String.class,
                obligationId, attemptId, invocation.commandId(), invocation.intentId())
                .stream().findFirst().orElseThrow(() -> rejected("Capture Attempt is not eligible for a new effect"));
        if (obligation.successfulAttempt() != null) {
            throw rejected("Obligation already has a successful Attempt");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM closure_tombstones WHERE obligation_id = ? AND operation = 'CAPTURE'
                    AND attempt_id = ? AND command_id = ? AND closed_generation >= ?)
                """, Boolean.class, obligationId, attemptId, invocation.commandId(), invocation.generation()))) {
            throw rejected("Capture Attempt is closed for this generation");
        }
        boolean posted = jdbc.update("""
                UPDATE mock_accounts SET balance = balance - ?, version = version + 1
                WHERE account_id = ? AND balance >= ?
                """, obligation.amount(), obligation.accountId(), obligation.amount()) == 1;
        if (posted) {
            jdbc.update("""
                    INSERT INTO payment_ledger (account_id, obligation_id, attempt_id, direction, amount, currency,
                        operation_key) VALUES (?, ?, ?, 'DEBIT', ?, ?, ?)
                    """, obligation.accountId(), obligationId, attemptId, obligation.amount(), obligation.currency(), key);
        }
        String outcome = posted ? "SUCCEEDED" : "FAILED";
        requireOne(jdbc.update("""
                UPDATE payment_attempts SET status = ?, debit_evidence = ?, reason_code = ?, retryable = ?,
                    completed_at = statement_timestamp(), updated_at = statement_timestamp(), version = version + 1
                WHERE attempt_id = ? AND status = 'IN_PROGRESS'
                """, outcome, posted ? "POSTED" : "NO_DEBIT", posted ? null : "INSUFFICIENT_BALANCE", !posted, attemptId));
        if (posted) {
            requireOne(jdbc.update("""
                    UPDATE payment_obligations SET successful_attempt_id = ?, version = version + 1
                    WHERE obligation_id = ? AND successful_attempt_id IS NULL
                    """, attemptId, obligationId));
        }
        requireOne(jdbc.update("""
                INSERT INTO operation_journal (owner_service, operation, command_id, intent_id, target_transaction_id,
                    idempotency_key, request_hash, hash_schema_version, response_snapshot, final_status, completed_at)
                SELECT 'payment-service', 'CAPTURE', command_id, intent_id, ?, idempotency_key, payload_hash,
                    hash_schema_version, jsonb_build_object('paymentId', payment_id, 'attemptId', attempt_id,
                        'obligationId', obligation_id, 'orderId', ?, 'commandId', command_id,
                        'status', status, 'amount', amount::text,
                        'currency', currency, 'idempotencyKey', idempotency_key, 'reasonCode', reason_code,
                        'debitEvidence', debit_evidence, 'retryable', retryable,
                        'createdAt', to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                        'capturedAt', CASE WHEN status = 'SUCCEEDED'
                            THEN to_char(completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END),
                    status, completed_at FROM payment_attempts WHERE attempt_id = ?
                """, invocation.targetTransactionId(), orderId, attemptId));
        return outcome;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void postRefund(String orderId, UUID obligationId, String verifiedPrincipalId, String refundId,
            Invocation invocation) {
        var obligation = lockActiveObligation(orderId, obligationId, verifiedPrincipalId);
        String key = lockRefundScope(obligationId, obligation, refundId, invocation);
        requireOne(jdbc.update("""
                UPDATE mock_accounts SET balance = balance + ?, version = version + 1 WHERE account_id = ?
                """, obligation.amount(), obligation.accountId()));
        jdbc.update("""
                INSERT INTO payment_ledger (account_id, obligation_id, refund_id, direction, amount, currency,
                    operation_key) VALUES (?, ?, ?, 'CREDIT', ?, ?, ?)
                """, obligation.accountId(), obligationId, refundId, obligation.amount(), obligation.currency(), key);
        requireOne(jdbc.update("""
                UPDATE refund_obligations SET status = 'SUCCEEDED', completed_at = statement_timestamp(),
                    updated_at = statement_timestamp() WHERE refund_id = ? AND status = 'IN_PROGRESS'
                """, refundId));
        requireOne(jdbc.update("""
                INSERT INTO operation_journal (owner_service, operation, command_id, intent_id, target_transaction_id,
                    idempotency_key, request_hash, hash_schema_version, response_snapshot, final_status, completed_at)
                SELECT 'payment-service', 'REFUND', r.command_id, r.intent_id, ?, r.idempotency_key, r.payload_hash,
                    r.hash_schema_version,
                    jsonb_build_object('refundId', r.refund_id, 'paymentId', a.payment_id, 'orderId', ?,
                        'status', r.status, 'amount', r.amount::text, 'currency', r.currency, 'reason', r.reason,
                        'idempotencyKey', r.idempotency_key,
                        'createdAt', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                        'refundedAt', to_char(r.completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')),
                    r.status, r.completed_at FROM refund_obligations r
                    JOIN payment_attempts a ON a.attempt_id = r.successful_attempt_id WHERE r.refund_id = ?
                """, invocation.targetTransactionId(), orderId, refundId));
    }

    /** Lock/create the verified, identity-only obligation without taking any account lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockClosureScope(String orderId, UUID obligationId, String verifiedPrincipalId, UUID attemptId) {
        mode.requireCanonicalWriter(orderId);
        jdbc.update("""
                INSERT INTO payment_obligations (obligation_id, order_id, owner_principal_id, status)
                VALUES (?, ?, ?, 'GUARD_ONLY') ON CONFLICT (order_id) DO NOTHING
                """, obligationId, orderId, verifiedPrincipalId);
        if (jdbc.queryForList("""
                SELECT obligation_id FROM payment_obligations
                WHERE obligation_id = ? AND order_id = ? AND owner_principal_id = ? FOR UPDATE
                """, UUID.class, obligationId, orderId, verifiedPrincipalId).isEmpty()) {
            throw rejected("Closure does not match the verified obligation");
        }
        jdbc.queryForList("SELECT attempt_id FROM payment_attempts WHERE obligation_id = ? AND attempt_id = ? FOR UPDATE",
                UUID.class, obligationId, attemptId);
    }

    private Obligation lockActiveObligation(String orderId, UUID obligationId, String verifiedPrincipalId) {
        mode.requireCanonicalWriter(orderId);
        var account = jdbc.query("SELECT account_id, currency FROM mock_accounts WHERE principal_id = ? FOR UPDATE",
                (rs, row) -> new Account(rs.getString(1), rs.getString(2)), verifiedPrincipalId)
                .stream().findFirst().orElseThrow(() -> rejected("No account for the verified principal"));
        return jdbc.query("""
                SELECT account_id, amount, currency, successful_attempt_id FROM payment_obligations
                WHERE obligation_id = ? AND order_id = ? AND owner_principal_id = ?
                  AND account_id = ? AND currency = ? AND status = 'ACTIVE' FOR UPDATE
                """, (rs, row) -> new Obligation(rs.getString(1), rs.getBigDecimal(2),
                rs.getString(3), rs.getObject(4, UUID.class)),
                obligationId, orderId, verifiedPrincipalId, account.id(), account.currency())
                .stream().findFirst().orElseThrow(() -> rejected("Active obligation does not match the verified account"));
    }

    private void lockAttempt(UUID obligationId, UUID attemptId) {
        if (attemptId == null || jdbc.queryForList("""
                SELECT attempt_id FROM payment_attempts WHERE obligation_id = ? AND attempt_id = ? FOR UPDATE
                """, UUID.class, obligationId, attemptId).isEmpty()) {
            throw rejected("Attempt does not match the verified obligation");
        }
    }

    private String lockRefundScope(UUID obligationId, Obligation obligation, String refundId, Invocation invocation) {
        lockAttempt(obligationId, obligation.successfulAttempt());
        return jdbc.queryForList("""
                SELECT idempotency_key FROM refund_obligations
                WHERE obligation_id = ? AND successful_attempt_id = ? AND refund_id = ? AND status = 'IN_PROGRESS'
                  AND command_id = ? AND intent_id = ?
                FOR UPDATE
                """, String.class,
                obligationId, obligation.successfulAttempt(), refundId, invocation.commandId(), invocation.intentId())
                .stream().findFirst()
                .orElseThrow(() -> rejected("Refund invocation does not match an open Refund with a posted debit"));
    }

    private static void requireOne(int count) {
        if (count != 1) throw rejected("Payment transaction did not update the expected record");
    }

    private static IllegalStateException rejected(String message) {
        return new IllegalStateException(message);
    }
}
