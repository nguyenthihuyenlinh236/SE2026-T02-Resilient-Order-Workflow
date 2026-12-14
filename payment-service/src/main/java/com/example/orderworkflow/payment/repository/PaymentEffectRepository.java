package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.PaymentException;
import java.math.BigDecimal;
import java.util.Optional;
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
    private record Preparation(String status, String accountId, BigDecimal amount, String currency,
            UUID successfulAttempt) {}
    private record Attempt(UUID id, String paymentId, int ordinal, UUID commandId, UUID intentId,
            String key, String hash, String hashVersion, String status, String debitEvidence, boolean retryable) {}
    private record LockedCapture(Account account, BigDecimal amount, boolean hydrate, String existingPaymentId) {}
    public record LockedRefund(UUID successfulAttemptId, BigDecimal amount, String currency,
            Optional<String> existingRefundId) {}

    /** Serialize a Capture replay check and any subsequent write with other Capture transactions. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCaptureWriter(String orderId, String verifiedPrincipalId) {
        mode.requireCanonicalWriter(orderId);
        lockAccount(verifiedPrincipalId);
    }

    /** Hold the Capture scope through Gate, creating at most a rollbackable identity-only obligation. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCaptureForGate(CanonicalCaptureCommand command, String verifiedPrincipalId,
            String verifiedPayloadHash, int verifiedOrdinal) {
        lockEligibleCapture(command, verifiedPrincipalId, verifiedPayloadHash, verifiedOrdinal);
    }

    /** Recheck the locked predicates and prepare a write after Gate authorizes this transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public String prepareCapture(CanonicalCaptureCommand command, String verifiedPrincipalId,
            String verifiedPayloadHash, int verifiedOrdinal, Invocation acceptedInvocation) {
        if (acceptedInvocation == null
                || !command.commandId().equals(acceptedInvocation.commandId())
                || !command.intentId().equals(acceptedInvocation.intentId())
                || command.generation() != acceptedInvocation.generation()) {
            throw rejected("Capture does not match the verified Order grant");
        }
        var locked = lockEligibleCapture(command, verifiedPrincipalId, verifiedPayloadHash, verifiedOrdinal);
        if (locked.existingPaymentId() != null) return locked.existingPaymentId();
        if (locked.hydrate()) {
            requireOne(jdbc.update("""
                    UPDATE payment_obligations SET status = 'ACTIVE', account_id = ?, amount = ?, currency = ?,
                        version = version + 1 WHERE obligation_id = ? AND status = 'GUARD_ONLY'
                    """, locked.account().id(), locked.amount(), locked.account().currency(), command.obligationId()));
        }
        String paymentId = UUID.randomUUID().toString();
        requireOne(jdbc.update("""
                INSERT INTO payment_attempts (attempt_id, payment_id, obligation_id, ordinal, command_id,
                    intent_id, idempotency_key, payload_hash, hash_schema_version, amount, currency)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'canonical-v1', ?, ?) ON CONFLICT DO NOTHING
                """, command.attemptId(), paymentId, command.obligationId(), verifiedOrdinal, command.commandId(),
                command.intentId(), command.idempotencyKey(), command.payloadHash(), locked.amount(),
                locked.account().currency()));
        return paymentId;
    }

    private LockedCapture lockEligibleCapture(CanonicalCaptureCommand command, String verifiedPrincipalId,
            String verifiedPayloadHash, int verifiedOrdinal) {
        if (!command.ownerPrincipalId().equals(verifiedPrincipalId)
                || !command.payloadHash().equals(verifiedPayloadHash) || verifiedOrdinal < 1) {
            throw rejected("Capture does not match the verified Order grant");
        }
        mode.requireCanonicalWriter(command.orderId());
        Account account = lockAccount(verifiedPrincipalId);
        if (!account.currency().equals(command.currency())) {
            throw rejected("Capture currency does not match the verified account");
        }
        insertGuardObligation(command.orderId(), command.obligationId(), verifiedPrincipalId);
        var scope = jdbc.query("""
                SELECT status, account_id, amount, currency, successful_attempt_id
                FROM payment_obligations
                WHERE obligation_id = ? AND order_id = ? AND owner_principal_id = ? FOR UPDATE
                """, (rs, row) -> new Preparation(rs.getString(1), rs.getString(2), rs.getBigDecimal(3),
                rs.getString(4), rs.getObject(5, UUID.class)),
                command.obligationId(), command.orderId(), verifiedPrincipalId)
                .stream().findFirst().orElseThrow(() -> rejected("Capture does not match the verified obligation"));
        BigDecimal amount = new BigDecimal(command.amount());
        boolean hydrate = "GUARD_ONLY".equals(scope.status());
        if (!hydrate && (!account.id().equals(scope.accountId()) || !account.currency().equals(scope.currency())
                || amount.compareTo(scope.amount()) != 0)) {
            throw rejected("Capture amount or account does not match the obligation");
        }
        if (scope.successfulAttempt() != null) {
            throw rejected("Obligation already has a successful Attempt");
        }

        var latest = jdbc.query("""
                SELECT attempt_id, payment_id, ordinal, command_id, intent_id, idempotency_key, payload_hash,
                       hash_schema_version, status, debit_evidence, retryable
                FROM payment_attempts WHERE obligation_id = ?
                ORDER BY ordinal DESC LIMIT 1 FOR UPDATE
                """, (rs, row) -> new Attempt(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getString(6), rs.getString(7),
                rs.getString(8), rs.getString(9), rs.getString(10), rs.getBoolean(11)), command.obligationId())
                .stream().findFirst();
        requireCaptureNotClosed(command.obligationId(), command.attemptId(), command.commandId(), command.generation());
        if (latest.isPresent() && latest.get().id().equals(command.attemptId())) {
            var attempt = latest.get();
            if (attempt.ordinal() != verifiedOrdinal || !attempt.commandId().equals(command.commandId())
                    || !attempt.intentId().equals(command.intentId()) || !attempt.key().equals(command.idempotencyKey())
                    || !attempt.hash().equals(command.payloadHash()) || !"canonical-v1".equals(attempt.hashVersion())
                    || !"IN_PROGRESS".equals(attempt.status())) {
                throw rejected("Existing Attempt does not match an eligible Capture");
            }
            return new LockedCapture(account, amount, hydrate, attempt.paymentId());
        }
        if (latest.isEmpty() ? verifiedOrdinal != 1
                : (long) latest.get().ordinal() + 1 != verifiedOrdinal || !"FAILED".equals(latest.get().status())
                    || !"NO_DEBIT".equals(latest.get().debitEvidence()) || !latest.get().retryable()) {
            throw rejected("Previous Attempt does not permit a new Capture Attempt");
        }
        return new LockedCapture(account, amount, hydrate, null);
    }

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

    /** Verify debit and classify replay in the same transaction that would create the Refund. */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedRefund lockVerifiedRefund(CanonicalRefundIdentity identity, UUID obligationId,
            String verifiedPrincipalId) {
        var obligation = lockActiveObligation(identity.orderId(), obligationId, verifiedPrincipalId);
        UUID attemptId = obligation.successfulAttempt();
        lockAttempt(obligationId, attemptId);
        var debit = jdbc.query("""
                SELECT l.amount, l.currency
                FROM payment_attempts a
                JOIN payment_ledger l ON l.obligation_id = a.obligation_id AND l.attempt_id = a.attempt_id
                WHERE a.obligation_id = ? AND a.attempt_id = ? AND a.payment_id = ?
                  AND a.status = 'SUCCEEDED' AND a.debit_evidence = 'POSTED'
                  AND l.direction = 'DEBIT' AND l.source_status = 'SUCCEEDED'
                  AND l.account_id = ? AND l.amount = ? AND l.currency = ?
                """, (rs, row) -> new AccountDebit(rs.getBigDecimal(1), rs.getString(2)),
                obligationId, attemptId, identity.paymentId(), obligation.accountId(),
                obligation.amount(), obligation.currency()).stream().findFirst()
                .orElseThrow(() -> rejected("Refund requires the matching successful Capture debit"));

        var existing = jdbc.query("""
                SELECT refund_id, idempotency_key, command_id, intent_id, payload_hash, hash_schema_version
                FROM refund_obligations WHERE obligation_id = ? AND successful_attempt_id = ? FOR UPDATE
                """, (rs, row) -> {
                    if (!identity.idempotencyKey().equals(rs.getString("idempotency_key"))
                            || !identity.commandId().equals(rs.getObject("command_id", UUID.class))
                            || !identity.intentId().equals(rs.getObject("intent_id", UUID.class))
                            || !"canonical-v1".equals(rs.getString("hash_schema_version"))
                            || !identity.payloadHash().equals(rs.getString("payload_hash"))) {
                        throw new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT",
                                "Refund identity does not match the existing Refund");
                    }
                    return rs.getString("refund_id");
                }, obligationId, attemptId).stream().findFirst();
        return new LockedRefund(attemptId, debit.amount(), debit.currency(), existing);
    }

    private record AccountDebit(BigDecimal amount, String currency) {}

    public record PreparedRefund(String refundId, boolean replay) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public PreparedRefund prepareRefund(CanonicalRefundIdentity identity, UUID obligationId,
            String verifiedPrincipalId) {
        var scope = lockVerifiedRefund(identity, obligationId, verifiedPrincipalId);
        if (scope.existingRefundId().isPresent()) {
            return new PreparedRefund(scope.existingRefundId().orElseThrow(), true);
        }

        String refundId = UUID.randomUUID().toString();
        int inserted = jdbc.update("""
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency, command_id, intent_id)
                VALUES (?, ?, ?, ?, ?, 'canonical-v1', ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, refundId, obligationId, scope.successfulAttemptId(), identity.idempotencyKey(),
                identity.payloadHash(), identity.reason().name(), scope.amount(), scope.currency(),
                identity.commandId(), identity.intentId());
        if (inserted != 1) {
            throw new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Refund identity is already bound");
        }
        return new PreparedRefund(refundId, false);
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
        requireCaptureNotClosed(obligationId, attemptId, invocation.commandId(), invocation.generation());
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
        insertGuardObligation(orderId, obligationId, verifiedPrincipalId);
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
        var account = lockAccount(verifiedPrincipalId);
        return jdbc.query("""
                SELECT account_id, amount, currency, successful_attempt_id FROM payment_obligations
                WHERE obligation_id = ? AND order_id = ? AND owner_principal_id = ?
                  AND account_id = ? AND currency = ? AND status = 'ACTIVE' FOR UPDATE
                """, (rs, row) -> new Obligation(rs.getString(1), rs.getBigDecimal(2),
                rs.getString(3), rs.getObject(4, UUID.class)),
                obligationId, orderId, verifiedPrincipalId, account.id(), account.currency())
                .stream().findFirst().orElseThrow(() -> rejected("Active obligation does not match the verified account"));
    }

    private Account lockAccount(String verifiedPrincipalId) {
        return jdbc.query("SELECT account_id, currency FROM mock_accounts WHERE principal_id = ? FOR UPDATE",
                (rs, row) -> new Account(rs.getString(1), rs.getString(2)), verifiedPrincipalId)
                .stream().findFirst().orElseThrow(() -> rejected("No account for the verified principal"));
    }

    private void insertGuardObligation(String orderId, UUID obligationId, String principalId) {
        jdbc.update("""
                INSERT INTO payment_obligations (obligation_id, order_id, owner_principal_id, status)
                VALUES (?, ?, ?, 'GUARD_ONLY') ON CONFLICT (order_id) DO NOTHING
                """, obligationId, orderId, principalId);
    }

    private void requireCaptureNotClosed(UUID obligationId, UUID attemptId, UUID commandId, long generation) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM closure_tombstones WHERE obligation_id = ? AND operation = 'CAPTURE'
                    AND attempt_id = ? AND command_id = ? AND closed_generation >= ?)
                """, Boolean.class, obligationId, attemptId, commandId, generation))) {
            throw rejected("Capture Attempt is closed for this generation");
        }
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
