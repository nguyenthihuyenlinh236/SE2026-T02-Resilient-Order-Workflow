package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** Local persistence primitives for future authenticated handlers after a matching Gate decision. */
@Repository
public class PaymentEffectRepository {
    private static final ObjectMapper PROOF_JSON = new ObjectMapper();
    /**
     * Shared durable admission rule for terminal demo Capture.
     * Only fixed internal SQL predicates may extend this query.
     */
    private static final String DEMO_ADMISSION_PREDICATE = """
              AND j.owner_service = 'payment-service'
              AND a.hash_schema_version = 'canonical-v1'
              AND EXISTS (
                  SELECT 1
                  FROM payment_demo_capture_admissions admission
                  JOIN payment_demo_sessions session
                    ON session.session_id = admission.session_id
                   AND session.principal_id = admission.principal_id
                   AND session.max_attempts = admission.max_attempts
                  WHERE admission.journal_id = p.journal_id
                    AND admission.operation = p.operation
                    AND admission.intent_id = p.intent_id
                    AND admission.command_id = p.command_id
                    AND admission.attempt_id = p.attempt_id
                    AND admission.obligation_id = a.obligation_id
                    AND admission.ordinal = a.ordinal
                    AND admission.payload_hash = j.request_hash
                    AND admission.order_id = o.order_id
                    AND admission.principal_id = o.owner_principal_id
                    AND admission.session_id = ?
                    AND admission.principal_id = ?
                    AND admission.max_attempts = ?
                    AND session.singleton = TRUE
                    AND admission.admission_slot BETWEEN 1
                        AND session.max_attempts
              )
            """;

    private final JdbcTemplate jdbc;
    private final PaymentWriteModeRepository mode;
    private final Set<String> captureDeliveryCohort;

    private JdbcTemplate captureJdbc() {
        CaptureSqlDeadline.apply(jdbc);
        return jdbc;
    }

    public PaymentEffectRepository(JdbcTemplate jdbc, PaymentWriteModeRepository mode) {
        this(jdbc, mode, false, "");
    }

    @Autowired
    public PaymentEffectRepository(JdbcTemplate jdbc, PaymentWriteModeRepository mode,
            @Value("${payment.evidence-delivery.fixture-enqueue-enabled:false}") boolean fixtureEnqueueEnabled,
            @Value("${payment.evidence-delivery.fixture-capture-cohort:}") String fixtureCaptureCohort) {
        this.jdbc = jdbc;
        this.mode = mode;
        this.captureDeliveryCohort = fixtureEnqueueEnabled
                ? Set.copyOf(StringUtils.commaDelimitedListToSet(fixtureCaptureCohort)) : Set.of();
    }

    public boolean deliveryEnabled(String orderId, UUID attemptId) {
        return captureDeliveryCohort.contains(orderId + ":" + attemptId);
    }

    /**
     * Reserve the next bounded demo slot under the session row lock.
     * Called only after authenticated replay and verified Attempt checks.
     * The lock must remain held through Gate, effect, proof and commit.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int lockDemoAdmissionSlot(
            UUID sessionId, String principalId, int maxAttempts,
            CanonicalCaptureCommand command, String verifiedPrincipalId) {

        if (sessionId == null || principalId == null
                || maxAttempts < 1 || maxAttempts > 100
                || !principalId.equals(verifiedPrincipalId)
                || !principalId.equals(command.ownerPrincipalId())
                || !captureDeliveryCohort.isEmpty()) {
            throw rejected("Capture does not match isolated demo admission");
        }

        var sessions = captureJdbc().queryForList("""
                SELECT session_id FROM payment_demo_sessions
                WHERE session_id = ? AND principal_id = ?
                  AND max_attempts = ? AND singleton = TRUE
                FOR UPDATE
                """, UUID.class, sessionId, principalId, maxAttempts);

        if (sessions.size() != 1) {
            throw new PaymentException(409, "GATE_DENIED",
                    "Isolated demo session does not match");
        }

        Integer existing = captureJdbc().queryForObject("""
                SELECT count(*) FROM payment_demo_capture_admissions
                WHERE attempt_id = ? OR intent_id = ? OR command_id = ?
                """, Integer.class, command.attemptId(),
                command.intentId(), command.commandId());

        if (!Integer.valueOf(0).equals(existing)) {
            throw rejected("Capture admission already exists without replay");
        }

        Integer used = captureJdbc().queryForObject("""
                SELECT count(*) FROM payment_demo_capture_admissions
                WHERE session_id = ?
                """, Integer.class, sessionId);

        if (used == null || used >= maxAttempts) {
            throw new PaymentException(409, "GATE_DENIED",
                    "Isolated demo Attempt cap exhausted");
        }

        return used + 1;
    }

    /**
     * Persist admission against the exact terminal Capture journal and proof.
     * No independent transaction, reset or historical backfill.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void persistDemoCaptureAdmission(
            UUID sessionId, String principalId, int maxAttempts,
            int slot, CanonicalCaptureCommand command,
            int verifiedOrdinal, Invocation invocation) {

        if (sessionId == null || principalId == null
                || !principalId.equals(command.ownerPrincipalId())
                || maxAttempts < 1 || maxAttempts > 100
                || slot < 1 || slot > maxAttempts
                || verifiedOrdinal < 1 || invocation == null
                || !command.commandId().equals(invocation.commandId())
                || !command.intentId().equals(invocation.intentId())
                || command.generation() != invocation.generation()
                || !captureDeliveryCohort.isEmpty()) {
            throw rejected("Invalid isolated demo Capture admission");
        }

        requireOne(captureJdbc().update("""
                INSERT INTO payment_demo_capture_admissions(
                    session_id, principal_id, max_attempts,
                    admission_slot, order_id, obligation_id,
                    attempt_id, journal_id, intent_id,
                    command_id, ordinal, payload_hash)
                SELECT s.session_id, s.principal_id, s.max_attempts,
                       ?, o.order_id, o.obligation_id,
                       a.attempt_id, j.journal_id, a.intent_id,
                       a.command_id, a.ordinal, a.payload_hash
                FROM payment_demo_sessions s
                JOIN payment_obligations o
                  ON o.owner_principal_id = s.principal_id
                JOIN payment_attempts a
                  ON a.obligation_id = o.obligation_id
                JOIN payment_journal_proof_history p
                  ON p.attempt_id = a.attempt_id
                 AND p.intent_id = a.intent_id
                 AND p.command_id = a.command_id
                 AND p.operation = 'CAPTURE'
                JOIN operation_journal j
                  ON j.journal_id = p.journal_id
                 AND j.operation = p.operation
                 AND j.intent_id = p.intent_id
                 AND j.command_id = p.command_id
                WHERE s.session_id = ?
                  AND s.principal_id = ?
                  AND s.max_attempts = ?
                  AND o.order_id = ?
                  AND o.obligation_id = ?
                  AND a.attempt_id = ?
                  AND a.intent_id = ?
                  AND a.command_id = ?
                  AND a.ordinal = ?
                  AND a.payload_hash = ?
                  AND a.hash_schema_version = 'canonical-v1'
                  AND j.owner_service = 'payment-service'
                  AND j.target_transaction_id = ?
                  AND j.idempotency_key = a.idempotency_key
                  AND j.request_hash = a.payload_hash
                  AND j.hash_schema_version = 'canonical-v1'
                  AND j.final_status = a.status
                  AND p.observed_at = j.completed_at
                  AND j.response_snapshot->>'orderId' = o.order_id
                  AND j.response_snapshot->>'obligationId' = o.obligation_id::text
                  AND j.response_snapshot->>'attemptId' = a.attempt_id::text
                  AND j.response_snapshot->>'commandId' = a.command_id::text
                  AND ((a.status = 'SUCCEEDED' AND a.debit_evidence = 'POSTED')
                    OR (a.status = 'FAILED' AND a.debit_evidence = 'NO_DEBIT'))
                """, slot, sessionId, principalId, maxAttempts,
                command.orderId(), command.obligationId(),
                command.attemptId(), command.intentId(),
                command.commandId(), verifiedOrdinal,
                command.payloadHash(), invocation.targetTransactionId()));
    }

    /**
     * Enqueue only the exact terminal Capture admitted in this transaction.
     * Does not grant dynamic Refund or Closure delivery.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueDemoCaptureEvidence(
            UUID sessionId, String principalId, int maxAttempts,
            int slot, CanonicalCaptureCommand command, Invocation invocation) {

        var validated = findValidatedCaptureEnvelope(
                DEMO_ADMISSION_PREDICATE + """
                  AND j.target_transaction_id = ?
                  AND j.idempotency_key = ?
                  AND EXISTS (
                      SELECT 1
                      FROM payment_demo_capture_admissions admission
                      WHERE admission.journal_id = p.journal_id
                        AND admission.admission_slot = ?
                  )
                  AND o.order_id = ?
                  AND a.obligation_id = ?
                  AND a.attempt_id = ?
                  AND p.intent_id = ?
                  AND p.command_id = ?
                  AND j.request_hash = ?
                """, sessionId, principalId, maxAttempts,
                invocation.targetTransactionId(),
                command.idempotencyKey(), slot,
                command.orderId(), command.obligationId(),
                command.attemptId(), command.intentId(),
                command.commandId(), command.payloadHash());

        if (validated.isEmpty()) {
            throw new IllegalStateException(
                    "Invalid persisted demo Capture proof");
        }

        requireOne(captureJdbc().update("""
                INSERT INTO payment_evidence_delivery
                    (delivery_id, journal_id, correlation_id,
                     state, next_action, next_attempt_at)
                SELECT j.journal_id, j.journal_id, ?,
                       'PENDING', 'POST', clock_timestamp()
                FROM payment_demo_capture_admissions d
                JOIN payment_journal_proof_history p
                  ON p.journal_id = d.journal_id
                 AND p.operation = 'CAPTURE'
                 AND p.attempt_id = d.attempt_id
                 AND p.intent_id = d.intent_id
                 AND p.command_id = d.command_id
                JOIN operation_journal j
                  ON j.journal_id = p.journal_id
                 AND j.operation = p.operation
                 AND j.intent_id = p.intent_id
                 AND j.command_id = p.command_id
                WHERE d.session_id = ?
                  AND d.principal_id = ?
                  AND d.max_attempts = ?
                  AND d.admission_slot = ?
                  AND d.order_id = ?
                  AND d.obligation_id = ?
                  AND d.attempt_id = ?
                  AND d.intent_id = ?
                  AND d.command_id = ?
                  AND d.payload_hash = ?
                  AND j.owner_service = 'payment-service'
                  AND j.target_transaction_id = ?
                  AND j.request_hash = d.payload_hash
                  AND j.idempotency_key = ?
                  AND j.hash_schema_version = 'canonical-v1'
                  AND p.observed_at = j.completed_at
                  AND ((j.final_status = 'SUCCEEDED'
                        AND j.response_snapshot->>'debitEvidence' = 'POSTED')
                    OR (j.final_status = 'FAILED'
                        AND j.response_snapshot->>'debitEvidence' = 'NO_DEBIT'))
                """, command.correlationId(),
                sessionId, principalId, maxAttempts, slot,
                command.orderId(), command.obligationId(),
                command.attemptId(), command.intentId(),
                command.commandId(), command.payloadHash(),
                invocation.targetTransactionId(), command.idempotencyKey()));
    }

    /** Refresh the current transaction limit immediately before Spring commits. */
    public void boundCaptureCommit() {
        CaptureSqlDeadline.apply(jdbc);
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
            requireOne(captureJdbc().update("""
                    UPDATE payment_obligations SET status = 'ACTIVE', account_id = ?, amount = ?, currency = ?,
                        version = version + 1 WHERE obligation_id = ? AND status = 'GUARD_ONLY'
                    """, locked.account().id(), locked.amount(), locked.account().currency(), command.obligationId()));
        }
        String paymentId = UUID.randomUUID().toString();
        requireOne(captureJdbc().update("""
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
        var scope = captureJdbc().query("""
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

        var latest = captureJdbc().query("""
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
        var debit = captureJdbc().query("""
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

        var existing = captureJdbc().query("""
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
        int inserted = captureJdbc().update("""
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
        String key = captureJdbc().queryForList("""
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
        boolean posted = captureJdbc().update("""
                UPDATE mock_accounts SET balance = balance - ?, version = version + 1
                WHERE account_id = ? AND balance >= ?
                """, obligation.amount(), obligation.accountId(), obligation.amount()) == 1;
        if (posted) {
            captureJdbc().update("""
                    INSERT INTO payment_ledger (account_id, obligation_id, attempt_id, direction, amount, currency,
                        operation_key) VALUES (?, ?, ?, 'DEBIT', ?, ?, ?)
                    """, obligation.accountId(), obligationId, attemptId, obligation.amount(), obligation.currency(), key);
        }
        String outcome = posted ? "SUCCEEDED" : "FAILED";
        requireOne(captureJdbc().update("""
                UPDATE payment_attempts SET status = ?, debit_evidence = ?, reason_code = ?, retryable = ?,
                    completed_at = statement_timestamp(), updated_at = statement_timestamp(), version = version + 1
                WHERE attempt_id = ? AND status = 'IN_PROGRESS'
                """, outcome, posted ? "POSTED" : "NO_DEBIT", posted ? null : "INSUFFICIENT_BALANCE", !posted, attemptId));
        if (posted) {
            requireOne(captureJdbc().update("""
                    UPDATE payment_obligations SET successful_attempt_id = ?, version = version + 1
                    WHERE obligation_id = ? AND successful_attempt_id IS NULL
                    """, attemptId, obligationId));
        }
        requireOne(captureJdbc().update("""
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

    /** Record the sole final proof for a newly journaled Capture while its Attempt lock is held. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void saveCaptureProof(CanonicalCaptureCommand command, Invocation invocation) {
        var journal = captureJdbc().queryForMap("""
                SELECT journal_id, completed_at, final_status,
                    response_snapshot->>'orderId' AS order_id, response_snapshot->>'paymentId' AS payment_id,
                    response_snapshot->>'reasonCode' AS reason_code, response_snapshot->>'amount' AS amount,
                    response_snapshot->>'currency' AS currency, response_snapshot->>'debitEvidence' AS debit_evidence,
                    (response_snapshot->>'retryable')::boolean AS retryable
                FROM operation_journal
                WHERE operation = 'CAPTURE' AND command_id = ? AND intent_id = ?
                  AND target_transaction_id = ? AND idempotency_key = ? AND request_hash = ?
                  AND hash_schema_version = 'canonical-v1' AND response_snapshot->>'attemptId' = ?
                  AND final_status IN ('SUCCEEDED', 'FAILED')
                """, command.commandId(), command.intentId(), invocation.targetTransactionId(),
                command.idempotencyKey(), command.payloadHash(), command.attemptId().toString());
        UUID journalId = (UUID) journal.get("journal_id");
        String evidenceId = UUID.randomUUID().toString();
        var observedAt = (java.sql.Timestamp) journal.get("completed_at");
        var version = PaymentProofVersionAllocator.next(
                captureJdbc(), command.intentId(), command.commandId(),
                command.attemptId(), "Capture proof stream identity mismatch");
        var fields = captureEvidenceFields(journal, command.intentId(), command.commandId(), command.attemptId(),
                evidenceId, version, observedAt, command.payloadHash());
        var result = PROOF_JSON.createObjectNode()
                .put("paymentId", (String) journal.get("payment_id"))
                .put("debitEvidence", (String) journal.get("debit_evidence"))
                .put("retryable", (Boolean) journal.get("retryable"));
        requireOne(captureJdbc().update("""
                    INSERT INTO payment_journal_proof_history
                        (journal_id, intent_id, command_id, operation, attempt_id, resource_version,
                         evidence_id, observed_at, evidence_hash, result)
                    VALUES (?, ?, ?, 'CAPTURE', ?, ?, ?, ?, ?, CAST(? AS jsonb))
                    """, journalId, command.intentId(), command.commandId(), command.attemptId(),
                    new java.math.BigDecimal(version), evidenceId, observedAt, captureEvidenceHash(fields), result.toString()));
        // Fixture allowlist entries are exact Order/Attempt pairs in the form orderId:attemptId.
        if (captureDeliveryCohort.contains(command.orderId() + ":" + command.attemptId())
                && ("SUCCEEDED".equals(journal.get("final_status")) || "NO_DEBIT".equals(journal.get("debit_evidence")))) {
            requireOne(captureJdbc().update("""
                    INSERT INTO payment_evidence_delivery
                        (delivery_id, journal_id, correlation_id, state, next_action, next_attempt_at)
                    VALUES (?, ?, ?, 'PENDING', 'POST', clock_timestamp())
                    """, journalId, journalId, command.correlationId()));
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueClosureEvidence(PaymentClosureBindings.Binding binding, BigInteger version, String correlationId) {
        if (!captureDeliveryCohort.contains(binding.orderId() + ":" + binding.attemptId())) return;
        requireOne(captureJdbc().update("""
                INSERT INTO payment_evidence_delivery
                    (delivery_id, closure_original_intent_id, closure_resource_version, correlation_id,
                     state, next_action, next_attempt_at)
                VALUES (?, ?, ?, ?, 'PENDING', 'POST', clock_timestamp())
                """, UUID.randomUUID(), binding.originalIntent(), new BigDecimal(version), correlationId));
    }

    /**
     * Dynamic demo delivery is restricted to an exact admitted Capture
     * and a currently owned, unexpired delivery claim.
     * Refund and Closure have no dynamic delivery path.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, timeout = 1)
    public Optional<JsonNode> findDemoDeliveryEnvelope(
            Claim claim, UUID sessionId,
            String principalId, int maxAttempts) {

        if (claim == null || sessionId == null
                || principalId == null
                || !principalId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                || maxAttempts < 1 || maxAttempts > 100
                || !captureDeliveryCohort.isEmpty()) {
            return Optional.empty();
        }

        return findValidatedCaptureEnvelope(
                DEMO_ADMISSION_PREDICATE + """
                  AND EXISTS (
                      SELECT 1
                      FROM payment_evidence_delivery d
                      WHERE d.journal_id = p.journal_id
                        AND d.delivery_id = ?
                        AND d.state = 'IN_FLIGHT'
                        AND d.claim_token = ?
                        AND d.next_action = ?
                        AND d.lease_until > clock_timestamp()
                  )
                """, sessionId, principalId, maxAttempts,
                claim.deliveryId(), claim.token(),
                claim.action().name());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, timeout = 1)
    public Optional<JsonNode> findDeliveryEnvelope(Claim claim) {

        var refundRefs = captureJdbc().queryForList("""
                SELECT p.intent_id, p.resource_version, p.command_id
                FROM payment_evidence_delivery d
                JOIN payment_journal_proof_history p
                  ON p.journal_id = d.journal_id
                WHERE d.delivery_id = ?
                  AND d.state = 'IN_FLIGHT'
                  AND d.claim_token = ?
                  AND d.next_action = ?
                  AND d.lease_until > clock_timestamp()
                  AND p.operation = 'REFUND'
                """, claim.deliveryId(), claim.token(),
                claim.action().name());

        if (!refundRefs.isEmpty()) {
            if (refundRefs.size() != 1) return Optional.empty();

            var ref = refundRefs.get(0);

            return findRefundDeliveryEnvelope(
                    (UUID) ref.get("intent_id"),
                    ((BigDecimal) ref.get("resource_version")).toBigIntegerExact(),
                    (UUID) ref.get("command_id"));
        }

        var captureEnvelope = findValidatedCaptureEnvelope("""
                  AND EXISTS (
                      SELECT 1
                      FROM payment_evidence_delivery d
                      WHERE d.journal_id = p.journal_id
                        AND d.delivery_id = ?
                        AND d.state = 'IN_FLIGHT'
                        AND d.claim_token = ?
                        AND d.next_action = ?
                        AND d.lease_until > clock_timestamp()
                  )
                """, claim.deliveryId(), claim.token(),
                claim.action().name());

        if (captureEnvelope.isPresent()) return captureEnvelope;
        var refs = captureJdbc().queryForList("""
                SELECT p.intent_id, p.resource_version, p.command_id
                FROM payment_evidence_delivery d JOIN payment_closure_proof_history p
                  ON p.intent_id=d.closure_original_intent_id AND p.resource_version=d.closure_resource_version
                WHERE d.delivery_id=? AND d.state='IN_FLIGHT' AND d.claim_token=?
                  AND d.next_action=? AND d.lease_until>clock_timestamp()
                """, claim.deliveryId(), claim.token(), claim.action().name());
        if (refs.isEmpty()) return Optional.empty();
        var ref = refs.get(0);
        return findClosureDeliveryEnvelope((UUID) ref.get("intent_id"),
                ((BigDecimal) ref.get("resource_version")).toBigIntegerExact(), (UUID) ref.get("command_id"));
    }

    @Transactional(readOnly = true, timeout = 2)
    public Optional<JsonNode> findClosureDeliveryEnvelope(UUID intentId, BigInteger version, UUID commandId) {
        try {
            var exact = findExactProof(intentId, version, "CAPTURE", commandId);
            if (exact.isEmpty()) return Optional.empty();
            var proof = exact.get();
            if (!Set.of("NO_EFFECT", "EFFECT_FOUND").contains(proof.path("status").asText())
                    || !proof.path("reasonCode").isNull() || !proof.path("resourceVersion").isIntegralNumber()
                    || !proof.path("evidenceId").asText().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                    || !captureDeliveryCohort.contains(proof.path("orderId").asText() + ":" + proof.path("attemptId").asText()))
                return Optional.empty();
            java.time.Instant.parse(proof.path("observedAt").asText());
            var envelope = ((com.fasterxml.jackson.databind.node.ObjectNode) proof).deepCopy();
            envelope.remove(java.util.List.of("commandKey", "result", "closure", "tombstone"));
            return envelope.size() == 16 ? Optional.of(envelope) : Optional.empty();
        } catch (IllegalStateException | java.time.DateTimeException invalidProof) {
            return Optional.empty();
        }
    }

    /**
     * Validate the persisted terminal Capture proof independently of delivery
     * state. Claim fencing remains a separate mandatory reader predicate.
     */
    private Optional<JsonNode> findValidatedCaptureEnvelope(
            String identityPredicate, Object... args) {
        var envelopes = captureJdbc().query("""
                SELECT p.intent_id, p.command_id, p.attempt_id, p.evidence_id, p.observed_at, p.evidence_hash, p.resource_version,
                       j.request_hash, j.final_status, j.response_snapshot->>'orderId' AS order_id,
                       j.response_snapshot->>'paymentId' AS payment_id, j.response_snapshot->>'reasonCode' AS reason_code,
                       j.response_snapshot->>'amount' AS amount, j.response_snapshot->>'currency' AS currency
                FROM payment_journal_proof_history p
                JOIN operation_journal j ON j.journal_id = p.journal_id AND j.operation = p.operation
                    AND j.intent_id = p.intent_id AND j.command_id = p.command_id
                JOIN payment_attempts a ON a.attempt_id = p.attempt_id AND a.command_id = p.command_id
                    AND a.intent_id = p.intent_id
                JOIN payment_obligations o ON o.obligation_id = a.obligation_id
                WHERE p.operation = 'CAPTURE' AND p.observed_at = j.completed_at
                  AND j.hash_schema_version = 'canonical-v1' AND j.request_hash = a.payload_hash
                  AND j.idempotency_key = a.idempotency_key
                  AND j.idempotency_key = 'payment:capture:' || a.obligation_id || ':' || a.attempt_id || ':v1'
                  AND j.response_snapshot->>'attemptId' = a.attempt_id::text
                  AND j.response_snapshot->>'obligationId' = a.obligation_id::text
                  AND j.response_snapshot->>'orderId' = o.order_id
                  AND j.response_snapshot->>'commandId' = j.command_id::text
                  AND j.response_snapshot->>'idempotencyKey' = j.idempotency_key
                  AND j.response_snapshot->>'paymentId' = a.payment_id
                  AND j.response_snapshot->>'amount' = a.amount::text AND j.response_snapshot->>'currency' = a.currency
                  AND j.response_snapshot->>'status' = j.final_status
                  AND j.response_snapshot->>'debitEvidence' = a.debit_evidence
                  AND j.response_snapshot->'retryable' = to_jsonb(a.retryable)
                  AND j.final_status = a.status
                  AND ((j.final_status = 'SUCCEEDED' AND j.response_snapshot->>'debitEvidence' = 'POSTED')
                    OR (j.final_status = 'FAILED' AND j.response_snapshot->>'debitEvidence' = 'NO_DEBIT'))
                  AND p.result = jsonb_build_object('paymentId', j.response_snapshot->'paymentId',
                      'debitEvidence', j.response_snapshot->'debitEvidence', 'retryable', j.response_snapshot->'retryable')
                """ + identityPredicate, (row, number) -> {
            var journalFields = new HashMap<String, Object>();
            for (String field : new String[] {"order_id", "payment_id", "reason_code", "amount", "currency", "final_status"}) {
                journalFields.put(field, row.getString(field));
            }
            String evidenceId = row.getString("evidence_id");
            if (!evidenceId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) return null;
            var fields = captureEvidenceFields(journalFields, row.getObject("intent_id", UUID.class),
                    row.getObject("command_id", UUID.class), row.getObject("attempt_id", UUID.class),
                    evidenceId, row.getBigDecimal("resource_version").toBigIntegerExact(), row.getTimestamp("observed_at"), row.getString("request_hash"));
            String hash = captureEvidenceHash(fields);
            if (!hash.equals(row.getString("evidence_hash"))) return null;
            var envelope = PROOF_JSON.createObjectNode();
            fields.forEach((name, value) -> envelope.set(name, PROOF_JSON.valueToTree(value)));
            return (JsonNode) envelope.put("evidenceHash", hash);
        }, args);

        CaptureSqlDeadline.apply(jdbc);

        return envelopes.size() == 1
                ? Optional.ofNullable(envelopes.get(0))
                : Optional.empty();
    }

    /**
     * Validate a terminal Capture against the exact durable demo session,
     * admission and persisted proof. Does not authorize a delivery claim.
     */
    @Transactional(readOnly = true, timeout = 2)
    public boolean hasValidatedDemoCaptureAdmission(
            UUID journalId, UUID sessionId,
            String principalId, int maxAttempts) {

        if (journalId == null || sessionId == null
                || principalId == null
                || !principalId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                || maxAttempts < 1 || maxAttempts > 100
                || !captureDeliveryCohort.isEmpty()) {
            return false;
        }

        return findValidatedCaptureEnvelope(
                DEMO_ADMISSION_PREDICATE + """
                  AND p.journal_id = ?
                """, sessionId, principalId,
                maxAttempts, journalId).isPresent();
    }

    static String captureEvidenceHash(TreeMap<String, Object> fields) {
        try {
            var preimage = PROOF_JSON.writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .writeValueAsString(fields).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(preimage));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash Capture proof", e);
        }
    }

    @Transactional(readOnly = true, timeout = 2)
    public Optional<JsonNode> findExactProof(UUID intentId, BigInteger version, String operation, UUID commandId) {
        if ("REFUND".equals(operation)) {
            return findRefundProof(intentId, version, commandId);
        }
        if (!"CAPTURE".equals(operation)) return Optional.empty();
        var closure = captureJdbc().queryForList("""
                SELECT snapshot::text, evidence_id, attempt_id FROM payment_closure_proof_history
                WHERE intent_id = ? AND resource_version = ? AND command_id = ?
                """, intentId, new java.math.BigDecimal(version), commandId);
        var capture = findCaptureProof(intentId, version, operation, commandId);
        if (closure.isEmpty()) return capture;
        if (capture.isPresent() || closure.size() != 1) {
            throw new IllegalStateException("Ambiguous historical proof");
        }
        try {
            var row = closure.get(0);
            var proof = PROOF_JSON.readTree((String) row.get("snapshot"));
            if (!intentId.toString().equals(proof.path("intentId").asText())
                    || !commandId.toString().equals(proof.path("commandId").asText())
                    || !operation.equals(proof.path("operation").asText())
                    || !"payment-service".equals(proof.path("sourceService").asText())
                    || !version.equals(proof.path("resourceVersion").bigIntegerValue())
                    || !row.get("evidence_id").equals(proof.path("evidenceId").asText())
                    || !row.get("attempt_id").toString().equals(proof.path("attemptId").asText())
                    || !proof.path("closure").isObject() || !proof.path("result").isNull()) {
                throw new IllegalStateException("Historical Closure proof binding mismatch");
            }
            var fields = new TreeMap<String, Object>();
            for (String name : java.util.List.of("evidenceId", "sourceService", "orderId", "intentId", "operation",
                    "commandId", "attemptId", "resourceId", "status", "reasonCode", "amount", "currency",
                    "resourceVersion", "observedAt", "commandPayloadHash")) {
                if (!proof.has(name)) throw new IllegalStateException("Incomplete Closure proof");
                fields.put(name, proof.get(name));
            }
            if (!captureEvidenceHash(fields).equals(proof.path("evidenceHash").asText())) {
                throw new IllegalStateException("Historical Closure proof hash mismatch");
            }
            var authority = captureJdbc().queryForList("""
                    SELECT p.snapshot::text FROM payment_closure_proof_history p
                    JOIN payment_closure_decisions d ON d.original_intent_id=p.intent_id
                        AND d.resource_version=p.resource_version
                    JOIN payment_closure_bindings b ON b.closure_id=d.closure_id
                        AND b.original_intent_id=p.intent_id AND b.original_command_id=p.command_id
                        AND b.attempt_id=p.attempt_id
                    JOIN payment_obligations o ON o.obligation_id=b.obligation_id
                        AND o.order_id=b.order_id AND o.owner_principal_id=b.owner_principal_id
                    JOIN closure_journal j ON j.closure_id=b.closure_id AND j.idempotency_key=b.closure_key
                        AND j.obligation_id=b.obligation_id AND j.attempt_id=b.attempt_id
                        AND j.command_id=b.original_command_id AND j.request_hash=b.closure_hash
                        AND j.operation='CAPTURE'
                    WHERE p.intent_id=? AND p.resource_version=? AND p.command_id=?
                      AND p.snapshot->>'orderId'=b.order_id
                      AND p.snapshot->>'commandKey'=b.original_key
                      AND p.snapshot->>'commandPayloadHash'=b.original_hash
                      AND p.snapshot->'resourceId'='null'::jsonb
                      AND p.snapshot->'amount'='null'::jsonb AND p.snapshot->'currency'='null'::jsonb
                      AND p.snapshot->'closure'->>'closureId'=b.closure_id
                      AND p.snapshot->'closure'->>'closureKey'=b.closure_key
                      AND p.snapshot->'closure'->>'closureRequestHash'=b.closure_hash
                      AND p.snapshot->'closure'->'generation'=to_jsonb(d.generation)
                      AND (
                        (p.snapshot->>'status'='EFFECT_UNRESOLVED'
                          AND p.snapshot->'closure'->'closedAt'='null'::jsonb
                          AND p.snapshot->'closure'->'effectId'='null'::jsonb
                          AND p.snapshot->'tombstone'='null'::jsonb)
                        OR
                        (p.snapshot->>'status'=j.status AND j.status IN ('NO_EFFECT','EFFECT_FOUND')
                          AND (p.snapshot->'closure'->>'closedAt')::timestamptz=j.closed_at
                          AND p.snapshot->'closure'->'effectId'=coalesce(to_jsonb(j.effect_id),'null'::jsonb)
                          AND ((j.status='EFFECT_FOUND' AND p.snapshot->'tombstone'='null'::jsonb)
                            OR (j.status='NO_EFFECT' AND EXISTS (
                              SELECT 1 FROM closure_tombstones t WHERE t.closure_id=b.closure_id
                                AND t.obligation_id=b.obligation_id AND t.attempt_id=b.attempt_id
                                AND t.command_id=b.original_command_id AND t.request_hash=b.closure_hash
                                AND t.closed_generation=d.generation AND t.no_effect_at=j.closed_at
                                AND p.snapshot->'tombstone'=jsonb_build_object(
                                  'intentId',b.original_intent_id,'commandId',b.original_command_id,
                                  'attemptId',b.attempt_id,'resourceId',NULL,
                                  'commandPayloadHash',b.original_hash,'closedGeneration',d.generation)
                            ))))
                      )
                    """, String.class, intentId, new java.math.BigDecimal(version), commandId);
            if (authority.size() != 1) {
                throw new IllegalStateException("Historical Closure authority is incomplete or inconsistent");
            }
            return Optional.of(proof);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Invalid Closure proof snapshot", e);
        }
    }

    @Transactional(readOnly = true, timeout = 2)
    public Optional<JsonNode> findCaptureProof(UUID intentId, BigInteger version, String operation, UUID commandId) {
        var rows = captureJdbc().queryForList("""
                SELECT p.attempt_id, p.evidence_id, p.resource_version, p.observed_at, p.evidence_hash, p.result::text,
                       j.idempotency_key, j.request_hash, j.final_status,
                       j.response_snapshot->>'orderId' AS order_id, j.response_snapshot->>'paymentId' AS payment_id,
                       j.response_snapshot->>'reasonCode' AS reason_code, j.response_snapshot->>'amount' AS amount,
                       j.response_snapshot->>'currency' AS currency
                FROM payment_journal_proof_history p
                JOIN operation_journal j ON j.journal_id = p.journal_id AND j.operation = p.operation
                    AND j.intent_id = p.intent_id AND j.command_id = p.command_id
                    AND j.response_snapshot->>'attemptId' = p.attempt_id::text
                WHERE p.intent_id = ? AND p.resource_version = ? AND p.operation = ? AND p.command_id = ?
                    AND j.hash_schema_version = 'canonical-v1' AND j.final_status IN ('SUCCEEDED', 'FAILED')
                """, intentId, new BigDecimal(version), operation, commandId);
        if (rows.isEmpty()) return Optional.empty();
        var saved = rows.get(0);
        var fields = captureEvidenceFields(saved, intentId, commandId, (UUID) saved.get("attempt_id"),
                (String) saved.get("evidence_id"), ((BigDecimal) saved.get("resource_version")).toBigIntegerExact(),
                (java.sql.Timestamp) saved.get("observed_at"), (String) saved.get("request_hash"));
        var proof = PROOF_JSON.createObjectNode();
        fields.forEach((name, value) -> proof.set(name, PROOF_JSON.valueToTree(value)));
        proof.put("evidenceHash", (String) saved.get("evidence_hash"));
        proof.put("commandKey", (String) saved.get("idempotency_key"));
        try {
            proof.set("result", PROOF_JSON.readTree((String) saved.get("result")));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid persisted Capture proof", e);
        }
        proof.putNull("closure");
        proof.putNull("tombstone");
        return Optional.of(proof);
    }

    /**
     * Append the final Refund proof in the same transaction as its owner effect.
     * The caller must retain the verified Obligation lock through commit.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void saveRefundProof(
            CanonicalRefundIdentity identity,
            UUID obligationId,
            UUID attemptId,
            Invocation invocation) {

        var journal = captureJdbc().queryForMap("""
                SELECT j.journal_id, j.completed_at, j.final_status, r.reason_code,
                    j.response_snapshot->>'orderId' AS order_id,
                    j.response_snapshot->>'paymentId' AS payment_id,
                    j.response_snapshot->>'refundId' AS refund_id,
                    j.response_snapshot->>'amount' AS amount,
                    j.response_snapshot->>'currency' AS currency
                FROM operation_journal j
                JOIN refund_obligations r
                  ON r.intent_id = j.intent_id
                 AND r.command_id = j.command_id
                 AND r.idempotency_key = j.idempotency_key
                 AND r.payload_hash = j.request_hash
                JOIN payment_attempts a
                  ON a.attempt_id = r.successful_attempt_id
                 AND a.obligation_id = r.obligation_id
                JOIN payment_obligations o
                  ON o.obligation_id = r.obligation_id
                 AND o.successful_attempt_id = a.attempt_id
                WHERE j.owner_service = 'payment-service'
                  AND j.operation = 'REFUND'
                  AND j.command_id = ?
                  AND j.intent_id = ?
                  AND j.target_transaction_id = ?
                  AND j.idempotency_key = ?
                  AND j.request_hash = ?
                  AND j.hash_schema_version = 'canonical-v1'
                  AND r.hash_schema_version = 'canonical-v1'
                  AND r.obligation_id = ?
                  AND r.successful_attempt_id = ?
                  AND a.payment_id = ?
                  AND o.order_id = ?
                  AND j.final_status = r.status AND r.status IN ('SUCCEEDED','FAILED')
                  AND a.status = 'SUCCEEDED'
                  AND a.debit_evidence = 'POSTED'
                  AND j.completed_at = r.completed_at
                  AND j.response_snapshot->>'status' = r.status
                  AND j.response_snapshot->>'refundId' = r.refund_id
                  AND j.response_snapshot->>'paymentId' = a.payment_id
                  AND j.response_snapshot->>'orderId' = o.order_id
                  AND j.response_snapshot->>'amount' = r.amount::text
                  AND j.response_snapshot->>'currency' = r.currency
                  AND j.response_snapshot->>'reason' = r.reason
                  AND j.response_snapshot->>'idempotencyKey' = r.idempotency_key
                  AND r.amount=o.amount AND r.currency=o.currency
                  AND ((r.status='SUCCEEDED' AND r.reason_code IS NULL AND EXISTS (
                      SELECT 1 FROM payment_ledger l
                      WHERE l.refund_id=r.refund_id AND l.obligation_id=r.obligation_id
                        AND l.account_id=o.account_id AND l.operation_key=r.idempotency_key
                        AND l.direction='CREDIT' AND l.status='POSTED'
                        AND l.amount=r.amount AND l.currency=r.currency))
                    OR (r.status='FAILED' AND r.manual_intervention AND r.reason_code IS NOT NULL
                        AND j.response_snapshot->'refundedAt'='null'::jsonb
                        AND NOT EXISTS (SELECT FROM payment_ledger WHERE refund_id=r.refund_id)))
                """, identity.commandId(), identity.intentId(),
                invocation.targetTransactionId(), identity.idempotencyKey(),
                identity.payloadHash(), obligationId, attemptId,
                identity.paymentId(), identity.orderId());

        var version = PaymentProofVersionAllocator.nextRefund(
                captureJdbc(), identity.intentId(), identity.commandId(),
                attemptId, obligationId);

        UUID journalId = (UUID) journal.get("journal_id");
        String evidenceId = UUID.randomUUID().toString();
        var observedAt = (java.sql.Timestamp) journal.get("completed_at");

        var fields = captureEvidenceFields(
                journal, identity.intentId(), identity.commandId(),
                attemptId, evidenceId, version, observedAt,
                identity.payloadHash());

        fields.put("operation", "REFUND");

        var result = PROOF_JSON.createObjectNode()
                .put("refundId", (String) journal.get("refund_id"))
                .put("paymentId", (String) journal.get("payment_id"));

        requireOne(captureJdbc().update("""
                INSERT INTO payment_journal_proof_history
                    (journal_id, intent_id, command_id, operation,
                     attempt_id, resource_version, evidence_id,
                     observed_at, evidence_hash, result)
                VALUES (?, ?, ?, 'REFUND', ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, journalId, identity.intentId(), identity.commandId(),
                attemptId, new BigDecimal(version), evidenceId,
                observedAt, captureEvidenceHash(fields), result.toString()));
    }

    @Transactional(readOnly = true, timeout = 2)
    public Optional<JsonNode> findRefundDeliveryEnvelope(
            UUID intentId, BigInteger version, UUID commandId) {
        try {
            var exact = findRefundProof(intentId, version, commandId);
            if (exact.isEmpty()) return Optional.empty();

            var proof = exact.get();

            boolean failed = "FAILED".equals(proof.path("status").asText());
            if ((!failed && !"SUCCEEDED".equals(proof.path("status").asText()))
                    || (failed ? !proof.path("reasonCode").asText("").matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                               : !proof.path("reasonCode").isNull())
                    || !proof.path("resourceVersion").isIntegralNumber()
                    || !proof.path("evidenceId").asText()
                            .matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                    || !captureDeliveryCohort.contains(
                            proof.path("orderId").asText() + ":"
                            + proof.path("attemptId").asText())) {
                return Optional.empty();
            }

            java.time.Instant.parse(proof.path("observedAt").asText());

            var envelope =
                    ((com.fasterxml.jackson.databind.node.ObjectNode) proof)
                            .deepCopy();

            envelope.remove(java.util.List.of(
                    "commandKey", "result", "closure", "tombstone"));

            return envelope.size() == 16
                    ? Optional.of(envelope) : Optional.empty();

        } catch (IllegalStateException | java.time.DateTimeException invalidProof) {
            return Optional.empty();
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueRefundEvidence(
            CanonicalRefundIdentity identity,
            UUID attemptId,
            String correlationId) {

        if (!deliveryEnabled(identity.orderId(), attemptId)) return;

        requireOne(captureJdbc().update("""
                INSERT INTO payment_evidence_delivery
                    (delivery_id, journal_id, correlation_id,
                     state, next_action, next_attempt_at)
                SELECT j.journal_id, j.journal_id, ?,
                       'PENDING', 'POST', clock_timestamp()
                FROM operation_journal j
                JOIN payment_journal_proof_history p
                  ON p.journal_id = j.journal_id
                 AND p.intent_id = j.intent_id
                 AND p.command_id = j.command_id
                 AND p.operation = j.operation
                WHERE j.owner_service = 'payment-service'
                  AND j.operation = 'REFUND'
                  AND j.intent_id = ?
                  AND j.command_id = ?
                  AND j.idempotency_key = ?
                  AND j.request_hash = ?
                  AND j.hash_schema_version = 'canonical-v1'
                  AND j.final_status IN ('SUCCEEDED','FAILED')
                  AND p.attempt_id = ?
                  AND p.observed_at = j.completed_at
                """, correlationId, identity.intentId(),
                identity.commandId(), identity.idempotencyKey(),
                identity.payloadHash(), attemptId));
    }

    private Optional<JsonNode> findRefundProof(
            UUID intentId, BigInteger version, UUID commandId) {

        var rows = captureJdbc().queryForList("""
                SELECT p.attempt_id, p.evidence_id, p.resource_version,
                    p.observed_at, p.evidence_hash, p.result::text,
                    j.idempotency_key, j.request_hash, j.final_status, r.reason_code,
                    o.order_id, a.payment_id, r.refund_id,
                    r.amount::text AS amount, r.currency
                FROM payment_journal_proof_history p
                JOIN operation_journal j
                  ON j.journal_id = p.journal_id
                 AND j.operation = p.operation
                 AND j.intent_id = p.intent_id
                 AND j.command_id = p.command_id
                JOIN refund_obligations r
                  ON r.intent_id = p.intent_id
                 AND r.command_id = p.command_id
                 AND r.successful_attempt_id = p.attempt_id
                 AND r.idempotency_key = j.idempotency_key
                 AND r.payload_hash = j.request_hash
                JOIN payment_attempts a
                  ON a.attempt_id = r.successful_attempt_id
                 AND a.obligation_id = r.obligation_id
                JOIN payment_obligations o
                  ON o.obligation_id = r.obligation_id
                 AND o.successful_attempt_id = a.attempt_id
                JOIN payment_proof_versions v
                  ON v.evidence_id = p.evidence_id
                 AND v.intent_id = p.intent_id
                 AND v.command_id = p.command_id
                 AND v.attempt_id = p.attempt_id
                 AND v.resource_version = p.resource_version
                WHERE p.intent_id = ?
                  AND p.resource_version = ?
                  AND p.command_id = ?
                  AND p.operation = 'REFUND'
                  AND j.owner_service = 'payment-service'
                  AND j.hash_schema_version = 'canonical-v1'
                  AND r.hash_schema_version = 'canonical-v1'
                  AND j.final_status = r.status AND r.status IN ('SUCCEEDED','FAILED')
                  AND a.status = 'SUCCEEDED'
                  AND a.debit_evidence = 'POSTED'
                  AND p.observed_at = j.completed_at
                  AND j.completed_at = r.completed_at
                  AND j.response_snapshot->>'refundId' = r.refund_id
                  AND j.response_snapshot->>'paymentId' = a.payment_id
                  AND j.response_snapshot->>'orderId' = o.order_id
                  AND j.response_snapshot->>'status' = r.status
                  AND j.response_snapshot->>'amount' = r.amount::text
                  AND j.response_snapshot->>'currency' = r.currency
                  AND j.response_snapshot->>'reason' = r.reason
                  AND j.response_snapshot->>'idempotencyKey' = r.idempotency_key
                  AND r.amount=o.amount AND r.currency=o.currency
                  AND ((r.status='SUCCEEDED' AND r.reason_code IS NULL AND EXISTS (
                      SELECT 1 FROM payment_ledger l
                      WHERE l.refund_id=r.refund_id AND l.obligation_id=r.obligation_id
                        AND l.account_id=o.account_id AND l.operation_key=r.idempotency_key
                        AND l.direction='CREDIT' AND l.status='POSTED'
                        AND l.amount=r.amount AND l.currency=r.currency))
                    OR (r.status='FAILED' AND r.manual_intervention AND r.reason_code IS NOT NULL
                        AND j.response_snapshot->'refundedAt'='null'::jsonb
                        AND NOT EXISTS (SELECT FROM payment_ledger WHERE refund_id=r.refund_id)))
                """, intentId, new BigDecimal(version), commandId);

        if (rows.isEmpty()) {
            Integer count = captureJdbc().queryForObject("""
                    SELECT count(*) FROM payment_journal_proof_history
                    WHERE intent_id = ? AND resource_version = ?
                      AND command_id = ? AND operation = 'REFUND'
                    """, Integer.class, intentId,
                    new BigDecimal(version), commandId);

            if (!Integer.valueOf(0).equals(count)) {
                throw new IllegalStateException(
                        "Historical Refund authority mismatch");
            }

            return Optional.empty();
        }

        if (rows.size() != 1) {
            throw new IllegalStateException("Ambiguous historical Refund proof");
        }

        var saved = rows.get(0);

        var fields = captureEvidenceFields(
                saved, intentId, commandId,
                (UUID) saved.get("attempt_id"),
                (String) saved.get("evidence_id"), version,
                (java.sql.Timestamp) saved.get("observed_at"),
                (String) saved.get("request_hash"));

        fields.put("operation", "REFUND");

        String hash = captureEvidenceHash(fields);

        if (!hash.equals(saved.get("evidence_hash"))) {
            throw new IllegalStateException("Historical Refund proof hash mismatch");
        }

        var expectedResult = PROOF_JSON.createObjectNode()
                .put("refundId", (String) saved.get("refund_id"))
                .put("paymentId", (String) saved.get("payment_id"));

        try {
            var persistedResult = PROOF_JSON.readTree(
                    (String) saved.get("result"));

            if (!expectedResult.equals(persistedResult)) {
                throw new IllegalStateException(
                        "Historical Refund result mismatch");
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Invalid persisted Refund proof", e);
        }

        var proof = PROOF_JSON.createObjectNode();

        fields.forEach((name, value) ->
                proof.set(name, PROOF_JSON.valueToTree(value)));

        proof.put("evidenceHash", hash);
        proof.put("commandKey", (String) saved.get("idempotency_key"));
        proof.set("result", expectedResult);
        proof.putNull("closure");
        proof.putNull("tombstone");

        return Optional.of(proof);
    }

    static TreeMap<String, Object> captureEvidenceFields(Map<String, Object> journal, UUID intentId,
            UUID commandId, UUID attemptId, String evidenceId, BigInteger version, java.sql.Timestamp observedAt,
            String commandHash) {
        var fields = new TreeMap<String, Object>();
        fields.put("evidenceId", evidenceId);
        fields.put("sourceService", "payment-service");
        fields.put("orderId", journal.get("order_id"));
        fields.put("intentId", intentId.toString());
        fields.put("operation", "CAPTURE");
        fields.put("commandId", commandId.toString());
        fields.put("attemptId", attemptId.toString());
        fields.put("resourceId", journal.get("payment_id"));
        fields.put("status", journal.get("final_status"));
        fields.put("reasonCode", journal.get("reason_code"));
        fields.put("amount", journal.get("amount"));
        fields.put("currency", journal.get("currency"));
        fields.put("resourceVersion", version);
        fields.put("observedAt", observedAt.toInstant().toString());
        fields.put("commandPayloadHash", commandHash);
        return fields;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void postRefund(String orderId, UUID obligationId, String verifiedPrincipalId, String refundId,
            Invocation invocation) {
        var obligation = lockActiveObligation(orderId, obligationId, verifiedPrincipalId);
        String key = lockRefundScope(obligationId, obligation, refundId, invocation);
        requireOne(captureJdbc().update("""
                UPDATE mock_accounts SET balance = balance + ?, version = version + 1 WHERE account_id = ?
                """, obligation.amount(), obligation.accountId()));
        captureJdbc().update("""
                INSERT INTO payment_ledger (account_id, obligation_id, refund_id, direction, amount, currency,
                    operation_key) VALUES (?, ?, ?, 'CREDIT', ?, ?, ?)
                """, obligation.accountId(), obligationId, refundId, obligation.amount(), obligation.currency(), key);
        requireOne(captureJdbc().update("""
                UPDATE refund_obligations SET status = 'SUCCEEDED', completed_at = statement_timestamp(),
                    updated_at = statement_timestamp() WHERE refund_id = ? AND status = 'IN_PROGRESS'
                """, refundId));
        appendRefundJournal(orderId, refundId, invocation);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRejectedRefund(String orderId, UUID obligationId, String principalId, String refundId,
            Invocation invocation, String reasonCode) {
        lockRefund(orderId, obligationId, principalId, refundId, invocation);
        requireOne(captureJdbc().update("""
                UPDATE refund_obligations SET status='FAILED', manual_intervention=true, reason_code=?,
                    completed_at=statement_timestamp(), updated_at=statement_timestamp()
                WHERE refund_id=? AND status='IN_PROGRESS' AND command_id=? AND intent_id=?
                """, reasonCode, refundId, invocation.commandId(), invocation.intentId()));
        appendRefundJournal(orderId, refundId, invocation);
    }

    private void appendRefundJournal(String orderId, String refundId, Invocation invocation) {
        requireOne(captureJdbc().update("""
                INSERT INTO operation_journal (owner_service, operation, command_id, intent_id, target_transaction_id,
                    idempotency_key, request_hash, hash_schema_version, response_snapshot, final_status, completed_at)
                SELECT 'payment-service', 'REFUND', r.command_id, r.intent_id, ?, r.idempotency_key, r.payload_hash,
                    r.hash_schema_version,
                    jsonb_build_object('refundId', r.refund_id, 'paymentId', a.payment_id, 'orderId', ?,
                        'status', r.status, 'amount', r.amount::text, 'currency', r.currency, 'reason', r.reason,
                        'idempotencyKey', r.idempotency_key,
                        'createdAt', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                        'refundedAt', CASE WHEN r.status='SUCCEEDED' THEN
                            to_char(r.completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END),
                    r.status, r.completed_at FROM refund_obligations r
                    JOIN payment_attempts a ON a.attempt_id = r.successful_attempt_id
                    WHERE r.refund_id=? AND r.command_id=? AND r.intent_id=? AND r.status IN ('SUCCEEDED','FAILED')
                """, invocation.targetTransactionId(), orderId, refundId, invocation.commandId(), invocation.intentId()));
    }

    /** Lock/create the verified, identity-only obligation without taking any account lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockClosureScope(String orderId, UUID obligationId, String verifiedPrincipalId, UUID attemptId) {
        mode.requireCanonicalWriter(orderId);
        insertGuardObligation(orderId, obligationId, verifiedPrincipalId);
        if (captureJdbc().queryForList("""
                SELECT obligation_id FROM payment_obligations
                WHERE obligation_id = ? AND order_id = ? AND owner_principal_id = ? FOR UPDATE
                """, UUID.class, obligationId, orderId, verifiedPrincipalId).isEmpty()) {
            throw rejected("Closure does not match the verified obligation");
        }
        captureJdbc().queryForList("SELECT attempt_id FROM payment_attempts WHERE obligation_id = ? AND attempt_id = ? FOR UPDATE",
                UUID.class, obligationId, attemptId);
    }

    private Obligation lockActiveObligation(String orderId, UUID obligationId, String verifiedPrincipalId) {
        mode.requireCanonicalWriter(orderId);
        var account = lockAccount(verifiedPrincipalId);
        return captureJdbc().query("""
                SELECT account_id, amount, currency, successful_attempt_id FROM payment_obligations
                WHERE obligation_id = ? AND order_id = ? AND owner_principal_id = ?
                  AND account_id = ? AND currency = ? AND status = 'ACTIVE' FOR UPDATE
                """, (rs, row) -> new Obligation(rs.getString(1), rs.getBigDecimal(2),
                rs.getString(3), rs.getObject(4, UUID.class)),
                obligationId, orderId, verifiedPrincipalId, account.id(), account.currency())
                .stream().findFirst().orElseThrow(() -> rejected("Active obligation does not match the verified account"));
    }

    private Account lockAccount(String verifiedPrincipalId) {
        return captureJdbc().query("SELECT account_id, currency FROM mock_accounts WHERE principal_id = ? FOR UPDATE",
                (rs, row) -> new Account(rs.getString(1), rs.getString(2)), verifiedPrincipalId)
                .stream().findFirst().orElseThrow(() -> rejected("No account for the verified principal"));
    }

    private void insertGuardObligation(String orderId, UUID obligationId, String principalId) {
        captureJdbc().update("""
                INSERT INTO payment_obligations (obligation_id, order_id, owner_principal_id, status)
                VALUES (?, ?, ?, 'GUARD_ONLY') ON CONFLICT (order_id) DO NOTHING
                """, obligationId, orderId, principalId);
    }

    private void requireCaptureNotClosed(UUID obligationId, UUID attemptId, UUID commandId, long generation) {
        if (Boolean.TRUE.equals(captureJdbc().queryForObject("""
                SELECT EXISTS (SELECT 1 FROM closure_tombstones WHERE obligation_id = ? AND operation = 'CAPTURE'
                    AND attempt_id = ? AND command_id = ? AND closed_generation >= ?)
                """, Boolean.class, obligationId, attemptId, commandId, generation))) {
            throw rejected("Capture Attempt is closed for this generation");
        }
    }

    private void lockAttempt(UUID obligationId, UUID attemptId) {
        if (attemptId == null || captureJdbc().queryForList("""
                SELECT attempt_id FROM payment_attempts WHERE obligation_id = ? AND attempt_id = ? FOR UPDATE
                """, UUID.class, obligationId, attemptId).isEmpty()) {
            throw rejected("Attempt does not match the verified obligation");
        }
    }

    private String lockRefundScope(UUID obligationId, Obligation obligation, String refundId, Invocation invocation) {
        lockAttempt(obligationId, obligation.successfulAttempt());
        return captureJdbc().queryForList("""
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
