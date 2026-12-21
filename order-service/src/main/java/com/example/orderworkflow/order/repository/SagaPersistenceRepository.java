package com.example.orderworkflow.order.repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
public class SagaPersistenceRepository {
    private final org.springframework.jdbc.core.JdbcOperations jdbc;

    public SagaPersistenceRepository(JdbcTemplate jdbc) {
        this.jdbc = TtlTransactionBudget.scopedJdbc(jdbc);
    }

    public record Claim(UUID token, long generation, Instant leaseUntil) { }
    record LockedSaga(UUID id, String status, String branch, Claim claim, Timestamp now) {
        boolean owns(UUID token, long generation) {
            return token != null && token.equals(claim.token()) && generation == claim.generation()
                    && claim.leaseUntil().isAfter(now.toInstant());
        }

        boolean claimable() {
            return !"COMPLETED".equals(status);
        }
    }

    // All guard writers serialize on Order first. In particular this covers the
    // absence of a current Attempt, intent or evidence row when deciding under lock.
    Optional<LockedSaga> lock(String orderId) {
        return lock(orderId, null);
    }

    Optional<LockedSaga> lock(String orderId, UUID stepId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Saga guards require an enclosing transaction");
        }
        if (jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", orderId).isEmpty()) {
            return Optional.empty();
        }
        var saga = jdbc.query("""
                SELECT saga_id,status,branch,claim_token,generation,lease_until
                FROM sagas WHERE order_id=? FOR UPDATE
                """, (rs, n) -> {
                    Timestamp expiry = rs.getTimestamp("lease_until");
                    return new LockedSaga(rs.getObject("saga_id", UUID.class), rs.getString("status"),
                            rs.getString("branch"),
                            new Claim(rs.getObject("claim_token", UUID.class), rs.getLong("generation"),
                                    expiry == null ? null : expiry.toInstant()), null);
                }, orderId).stream().findFirst();
        if (saga.isEmpty()) return Optional.empty();
        var locked = saga.get();
        jdbc.queryForList("SELECT obligation_id FROM payment_obligations WHERE order_id=? FOR UPDATE", orderId);
        jdbc.queryForList("""
                SELECT a.attempt_id FROM payment_attempts a JOIN payment_obligations p
                    ON p.obligation_id=a.obligation_id
                WHERE p.order_id=? ORDER BY a.attempt_id FOR UPDATE OF a
                """, orderId);
        jdbc.queryForList("SELECT obligation_id FROM saga_obligations WHERE saga_id=? ORDER BY obligation_id FOR UPDATE", locked.id());
        jdbc.queryForList("SELECT intent_id FROM saga_intents WHERE saga_id=? ORDER BY intent_id FOR UPDATE", locked.id());
        jdbc.queryForList("SELECT c_intent_id FROM closure_dispatch_bindings WHERE saga_id=? ORDER BY c_intent_id FOR UPDATE", locked.id());
        jdbc.queryForList("SELECT evidence_id FROM verified_evidence WHERE order_id=? ORDER BY evidence_id FOR UPDATE", orderId);
        if (stepId != null && jdbc.queryForList(
                "SELECT step_id FROM saga_steps WHERE saga_id=? AND step_id=? FOR UPDATE",
                locked.id(), stepId).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new LockedSaga(locked.id(), locked.status(), locked.branch(), locked.claim(),
                jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class)));
    }

    @Transactional
    public Optional<Claim> initialClaim(String orderId, Duration lease) {
        return lock(orderId).filter(s -> s.claimable() && s.claim().token() == null)
                .map(s -> replaceClaim(s, UUID.randomUUID(), lease));
    }

    @Transactional
    public Optional<Claim> takeoverExpiredLease(String orderId, long observedGeneration, Duration lease) {
        return lock(orderId).filter(s -> s.claimable() && s.claim().generation() == observedGeneration
                        && s.claim().token() != null && !s.claim().leaseUntil().isAfter(s.now().toInstant()))
                .map(s -> replaceClaim(s, UUID.randomUUID(), lease));
    }

    @Transactional
    public Optional<Claim> continueWithCurrentClaim(String orderId, UUID token, long generation) {
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)).map(LockedSaga::claim);
    }

    @Transactional
    public Optional<Claim> renewLease(String orderId, UUID token, long generation, Duration lease) {
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)).map(s -> {
            var renewal = s.now().toInstant().plusMillis(leaseMillis(lease));
            var expiry = renewal.isAfter(s.claim().leaseUntil()) ? renewal : s.claim().leaseUntil();
            requireOne(jdbc.update("""
                    UPDATE sagas SET lease_until=?,updated_at=?,version=version+1
                    WHERE saga_id=? AND claim_token=? AND generation=? AND lease_until>?
                    """, Timestamp.from(expiry), s.now(), s.id(), token, generation, s.now()));
            return new Claim(token, generation, expiry);
        });
    }

    Claim replaceClaim(LockedSaga s, UUID token, Duration lease) {
        var expiry = s.now().toInstant().plusMillis(leaseMillis(lease));
        long generation = Math.incrementExact(s.claim().generation());
        requireOne(jdbc.update("""
                UPDATE sagas SET claim_token=?,claimed_at=?,lease_until=?,generation=?,updated_at=?,version=version+1
                WHERE saga_id=? AND generation=?
                """, token, s.now(), Timestamp.from(expiry), generation, s.now(), s.id(), s.claim().generation()));
        return new Claim(token, generation, expiry);
    }

    private static long leaseMillis(Duration lease) {
        long millis = lease.toMillis();
        if (millis <= 0) throw new IllegalArgumentException("Lease must be at least one millisecond");
        return millis;
    }

    private static void requireOne(int rows) {
        if (rows != 1) throw new IllegalStateException("Locked Saga write did not affect exactly one row");
    }

    public record Intent(UUID id, String operation, UUID commandId, String key, String payload, String hash,
            String hashVersion) { }

    // Persists a caller-validated business decision; does not grant dispatch.
    @Transactional
    public boolean insertIntent(String orderId, UUID token, long generation, Intent intent) {
        if ("CAPTURE".equals(intent.operation())) {
            throw new IllegalArgumentException("Capture intent must be persisted with its Attempt");
        }
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)
                && (!"LATE_REFUND".equals(s.branch()) || "REFUND".equals(intent.operation()))).map(s -> {
            insertIntent(s, intent);
            return true;
        }).orElse(false);
    }

    void insertIntent(LockedSaga s, Intent intent) {
        if ("legacy-pre-v006".equals(intent.hashVersion())) {
            throw new IllegalArgumentException("Legacy payload cannot create canonical intent");
        }
        requireOne(jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,
                    request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation,status,created_at,updated_at)
                VALUES (?,?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),?, ?,?,'AUTHORIZED',?,?)
                """, intent.id(), s.id(), intent.operation(), intent.commandId(), intent.key(), intent.payload(),
                intent.payload(), intent.hash(), intent.hashVersion(), s.claim().generation(), s.now(), s.now()));
        requireOne(jdbc.update("""
                INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,idempotency_key,
                    request_payload,saga_payload,payload_hash,status,intent_id,hash_schema_version,
                    policy_version,saga_generation,created_at,updated_at)
                SELECT gen_random_uuid(),i.saga_id,i.operation,i.command_id,o.correlation_id,i.idempotency_key,
                    i.request_payload,i.saga_payload,i.payload_hash,'NOT_STARTED',i.intent_id,i.hash_schema_version,
                    'canonical-v1',i.issued_generation,i.created_at,i.updated_at
                FROM saga_intents i JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
                WHERE i.intent_id=?
                """, intent.id()));
        if ("REFUND".equals(intent.operation())) bindRefundToSuccessfulCapture(s, intent);
    }

    private void bindRefundToSuccessfulCapture(LockedSaga s, Intent intent) {
        var attempts = jdbc.query("""
                SELECT a.attempt_id FROM sagas s JOIN orders o ON o.order_id=s.order_id
                JOIN payment_obligations p ON p.order_id=o.order_id
                JOIN payment_attempts a ON a.obligation_id=p.obligation_id
                    AND a.attempt_id=p.successful_attempt_id
                JOIN saga_intents capture ON capture.intent_id=a.intent_id AND capture.saga_id=s.saga_id
                JOIN verified_evidence e ON e.intent_id=capture.intent_id
                    AND e.payment_attempt_id=a.attempt_id
                WHERE s.saga_id=? AND a.status='SUCCEEDED' AND a.debit_evidence='POSTED'
                  AND a.payment_id=(CAST(? AS jsonb)->>'paymentId')
                  AND a.amount=o.total_amount AND a.currency=o.currency
                  AND capture.operation='CAPTURE' AND e.order_id=o.order_id
                  AND e.operation='CAPTURE' AND e.command_id=a.command_id
                  AND e.command_payload_hash=a.payload_hash
                  AND e.source_service='payment-service' AND e.status='SUCCEEDED'
                  AND e.entity_id=a.attempt_id::text AND (e.resource_id IS NULL OR e.resource_id=a.payment_id)
                  AND e.amount=a.amount AND e.currency=a.currency
                  AND e.payload->>'paymentId'=a.payment_id
                  AND e.payload->>'debitEvidence'='POSTED' AND e.evidence_hash IS NOT NULL
                """, (rs, row) -> rs.getObject(1, UUID.class), s.id(), intent.payload());
        if (attempts.size() != 1) {
            throw new IllegalArgumentException("Refund requires exactly one verified successful Capture Attempt");
        }
        requireOne(jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=? AND saga_id=?",
                attempts.get(0), intent.id(), s.id()));
    }

    enum CaptureResolution {
        KNOWN, NO_EFFECT, IN_PROGRESS, UNKNOWN;

        boolean unresolved() {
            return this == IN_PROGRESS || this == UNKNOWN;
        }
    }

    // Read only under the Order/Saga/Attempt/intent/evidence locks. A projection
    // is a conservative fallback only when there is no canonical current Attempt.
    CaptureResolution captureResolution(UUID sagaId) {
        return jdbc.queryForObject("""
                WITH current_capture AS (
                    SELECT o.order_id,p.current_attempt_id,p.successful_attempt_id,a.intent_id,
                        COALESCE(a.status,o.capture_status) AS status
                    FROM sagas s JOIN orders o ON o.order_id=s.order_id
                    LEFT JOIN payment_obligations p ON p.order_id=o.order_id
                    LEFT JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                    WHERE s.saga_id=?
                ), verified_no_effect AS (
                    SELECT i.intent_id FROM saga_intents i JOIN covered_order_evidence e ON e.intent_id=i.intent_id
                    JOIN current_capture c ON e.order_id=c.order_id
                    WHERE i.saga_id=? AND i.operation='CAPTURE' AND e.operation=i.operation
                        AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                        AND e.payment_attempt_id=i.payment_attempt_id AND e.entity_id=i.payment_attempt_id::text
                        AND e.source_service='payment-service' AND e.evidence_hash IS NOT NULL
                        AND e.status='NO_EFFECT' AND e.closure_closed_at IS NOT NULL
                        AND e.closure_generation>=COALESCE(i.dispatch_generation,
                                        CASE WHEN i.dispatch_authorized_at IS NULL
                                          AND i.hash_schema_version<>'legacy-pre-v006' THEN i.issued_generation END)
                        AND NOT EXISTS (SELECT 1 FROM verified_evidence success WHERE success.intent_id=i.intent_id
                            AND success.operation='CAPTURE' AND success.source_service='payment-service'
                            AND success.evidence_hash IS NOT NULL AND success.status='SUCCEEDED')
                )
                SELECT CASE
                    WHEN EXISTS (SELECT 1 FROM verified_evidence success WHERE success.order_id=c.order_id
                        AND success.operation='CAPTURE' AND success.source_service='payment-service'
                        AND success.status='SUCCEEDED' AND success.evidence_hash IS NOT NULL
                        AND (c.successful_attempt_id IS NULL OR c.status<>'SUCCEEDED'
                            OR success.payment_attempt_id IS DISTINCT FROM c.successful_attempt_id))
                        THEN 'UNKNOWN'
                    WHEN EXISTS (SELECT 1 FROM saga_intents i LEFT JOIN payment_attempts a
                            ON a.attempt_id=i.payment_attempt_id
                        WHERE i.saga_id=? AND i.operation='CAPTURE' AND i.status='DISPATCH_AUTHORIZED'
                            AND (a.attempt_id IS NULL OR a.status IN ('NOT_STARTED','UNKNOWN'))
                            AND NOT EXISTS (SELECT 1 FROM verified_no_effect n WHERE n.intent_id=i.intent_id))
                        THEN 'UNKNOWN'
                    WHEN c.successful_attempt_id IS NULL AND c.status<>'SUCCEEDED'
                        AND EXISTS (SELECT 1 FROM verified_no_effect n WHERE n.intent_id=c.intent_id)
                        THEN 'NO_EFFECT'
                    WHEN c.status IN ('UNKNOWN','IN_PROGRESS') THEN c.status
                    ELSE 'KNOWN' END
                FROM current_capture c
                """, (rs, n) -> CaptureResolution.valueOf(rs.getString(1)), sagaId, sagaId, sagaId);
    }

    public record CurrentAttempt(UUID obligationId, UUID attemptId, String status) { }

    public Optional<CurrentAttempt> findCurrentAttempt(String orderId) {
        return jdbc.query("""
                SELECT p.obligation_id,p.current_attempt_id,a.status FROM payment_obligations p
                LEFT JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                WHERE p.order_id=?
                """, (rs, n) -> new CurrentAttempt(rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class), rs.getString(3)), orderId).stream().findFirst();
    }

    // The caller supplies an already-authorized Attempt decision. The local
    // status, owner, consent, TTL and predecessor are rechecked during persistence.
    @Transactional
    public boolean insertCaptureAttempt(String orderId, UUID token, long generation, UUID obligationId,
            UUID expectedAttemptId, UUID newAttemptId, Intent intent) {
        if (!"CAPTURE".equals(intent.operation())) throw new IllegalArgumentException("Capture intent required");
        var locked = lock(orderId);
        if (locked.isEmpty()) return false;
        var s = locked.get();
        if (!s.claimable() || !s.owns(token, generation) || !"SUCCESS".equals(s.branch())) return false;
        var ordinal = eligibleOrdinal(orderId, obligationId, expectedAttemptId, s.now());
        if (ordinal.isEmpty()) return false;
        persistCaptureAttempt(orderId, s, obligationId, newAttemptId, intent, ordinal.get());
        return true;
    }

    public record RetryEligibility(boolean canRetryPayment, String retryReason) { }

    /** Advisory owner projection. A later mutation must re-read under canonical locks. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RetryEligibility retryEligibility(String orderId, String owner) {
        var attempt = jdbc.query("""
                SELECT p.obligation_id,p.current_attempt_id,a.status
                FROM payment_obligations p JOIN orders o USING(order_id)
                JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                WHERE p.order_id=? AND o.owner_principal_id=?
                  AND EXISTS (SELECT 1 FROM users u WHERE u.principal_id=o.owner_principal_id
                    AND u.status='ACTIVE' AND 'CUSTOMER'=ANY(u.roles))
                """, (rs, n) -> new CurrentAttempt(rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class), rs.getString(3)), orderId, owner).stream().findFirst();
        if (attempt.isEmpty()) return new RetryEligibility(false, null);
        var current = attempt.get();
        if (List.of("NOT_STARTED", "UNKNOWN", "IN_PROGRESS").contains(current.status())) {
            return new RetryEligibility(false, "ATTEMPT_ALREADY_OPEN");
        }
        var now = jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        return new RetryEligibility(eligibleOrdinal(orderId, current.obligationId(), current.attemptId(), now).isPresent(),
                null);
    }

    private record EligibleAttempt(UUID sagaId, int ordinal) { }

    Optional<Integer> eligibleOrdinal(String orderId, UUID obligationId, UUID expectedAttemptId, Timestamp now) {
        return jdbc.query("""
                SELECT s.saga_id,COALESCE(a.ordinal,0)+1 FROM payment_obligations p
                JOIN orders o ON o.order_id=p.order_id JOIN sagas s ON s.order_id=o.order_id
                LEFT JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                WHERE o.order_id=? AND p.obligation_id=? AND p.current_attempt_id IS NOT DISTINCT FROM ?
                  AND p.status='OPEN' AND p.successful_attempt_id IS NULL AND o.status='PENDING' AND o.expire_at>?
                  AND (a.attempt_id IS NOT NULL OR o.capture_status='NOT_STARTED')
                  AND NOT EXISTS (SELECT 1 FROM verified_evidence e WHERE e.order_id=o.order_id
                     AND e.operation='CAPTURE' AND e.source_service='payment-service'
                     AND e.status='SUCCEEDED' AND e.evidence_hash IS NOT NULL)
                  AND o.owner_principal_id IS NOT NULL AND p.owner_principal_id=o.owner_principal_id
                  AND o.consent_status='VERIFIED' AND s.forward_dispatch_open
                  AND s.branch='SUCCESS' AND s.status<>'COMPLETED'
                  AND EXISTS (SELECT 1 FROM verified_evidence e JOIN saga_intents i ON i.intent_id=e.intent_id
                    WHERE e.order_id=o.order_id AND i.saga_id=s.saga_id AND i.operation='RESERVE'
                      AND e.operation=i.operation AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                      AND e.source_service='inventory-service' AND e.evidence_hash IS NOT NULL
                      AND e.resource_id=o.reservation_id AND e.entity_id=o.reservation_id AND e.status='RESERVED'
                      AND i.request_payload->>'reservationId'=o.reservation_id)
                  AND NOT EXISTS (SELECT 1 FROM verified_evidence e WHERE e.order_id=o.order_id
                    AND e.evidence_hash IS NOT NULL AND e.source_service='inventory-service'
                    AND ((e.resource_id=o.reservation_id AND e.operation IN ('COMMIT','RELEASE','UNDO_COMMIT')
                         AND e.status IN ('COMMITTED','RELEASED'))
                      OR (e.operation='CANCEL' AND e.entity_id=o.order_id AND e.status='CANCELLATION_RECORDED')))
                  AND (a.attempt_id IS NULL AND o.capture_status='NOT_STARTED'
                       OR a.status='FAILED' AND a.retryable AND a.debit_evidence='NO_DEBIT'
                         AND EXISTS (SELECT 1 FROM verified_evidence e WHERE e.order_id=o.order_id
                            AND e.intent_id=a.intent_id AND e.command_id=a.command_id
                            AND e.payment_attempt_id=a.attempt_id AND e.command_payload_hash=a.payload_hash
                            AND e.operation='CAPTURE' AND e.source_service='payment-service'
                            AND e.status='FAILED' AND e.evidence_hash IS NOT NULL
                            AND e.payload->>'debitEvidence'='NO_DEBIT' AND e.payload->>'retryable'='true'))
                """, (rs, n) -> new EligibleAttempt(rs.getObject(1, UUID.class), rs.getInt(2)),
                orderId, obligationId, expectedAttemptId, now).stream().findFirst()
                .filter(candidate -> !captureResolution(candidate.sagaId()).unresolved())
                .map(EligibleAttempt::ordinal);

    }

    void persistCaptureAttempt(String orderId, LockedSaga s, UUID obligationId,
            UUID newAttemptId, Intent intent, int ordinal) {
        insertIntent(s, intent);
        requireOne(jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency,created_at,updated_at)
                SELECT ?,?,?,?,?,?,?,?,total_amount,currency,?,? FROM orders WHERE order_id=?
                """, newAttemptId, obligationId, ordinal, intent.commandId(), intent.id(), intent.key(),
                intent.hash(), intent.hashVersion(), s.now(), s.now(), orderId));
        requireOne(jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", newAttemptId, intent.id()));
        requireOne(jdbc.update("""
                UPDATE payment_obligations SET current_attempt_id=?,version=version+1,updated_at=? WHERE obligation_id=?
                """, newAttemptId, s.now(), obligationId));
        requireOne(jdbc.update("""
                UPDATE orders SET capture_status='NOT_STARTED',capture_verified=false,
                    payment_id=NULL,captured_amount=NULL,captured_currency=NULL,updated_at=?,version=version+1
                WHERE order_id=?
                """, s.now(), orderId));
    }

    public record Evidence(UUID id, UUID intentId, UUID commandId, UUID attemptId, String resourceId,
            String sourceService, String operation, String entityId, String version, String status,
            String payload, String commandHash, String evidenceHash, String hashVersion,
            String reasonCode, BigDecimal amount, String currency, Instant observedAt) { }

    // Only for evidence already authenticated/validated by the owner-facing caller.
    // Evidence can arrive after takeover; append/dedupe without changing claim or pointer.
    @Transactional
    public boolean recordVerifiedEvidence(String orderId, Evidence e) {
        return recordVerifiedEvidenceLocked(orderId, e,
                lock(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown Order Saga")));
    }

    boolean recordVerifiedEvidenceLocked(String orderId, Evidence e, LockedSaga saga) {
        if (List.of("NO_EFFECT", "EFFECT_FOUND", "EFFECT_UNRESOLVED").contains(e.status())) {
            throw new IllegalArgumentException("Closure status requires a verified destination journal");
        }
        return insertEvidenceLocked(orderId, e, null, saga, false);
    }

    public record ClosureJournal(String id, String key, long generation, Instant closedAt, String effectId) { }

    // e identifies the original command, while journal identifies the destination
    // closure request and reply. Caller verifies the owner, journal and tombstone
    // under API §13.4; local checks bind those facts to the persisted intent.
    @Transactional
    public boolean recordClosureEvidence(String orderId, Evidence e, ClosureJournal journal) {
        return recordClosureEvidenceLocked(orderId, e, journal,
                lock(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown Order Saga")));
    }

    boolean recordClosureEvidenceLocked(String orderId, Evidence e, ClosureJournal journal, LockedSaga saga) {
        return recordClosureEvidenceLocked(orderId, e, journal, saga, false);
    }

    boolean recordIntakeEvidenceLocked(String orderId, Evidence e, ClosureJournal journal, LockedSaga saga) {
        return journal == null ? insertEvidenceLocked(orderId, e, null, saga, true)
                : recordClosureEvidenceLocked(orderId, e, journal, saga, true);
    }

    private boolean recordClosureEvidenceLocked(String orderId, Evidence e, ClosureJournal journal, LockedSaga saga,
            boolean wireIdentity) {
        boolean capture = "CAPTURE".equals(e.operation());
        boolean inventory = List.of("RESERVE", "COMMIT", "CANCEL").contains(e.operation());
        String scope = capture && e.attemptId() != null ? e.attemptId().toString() : e.resourceId();
        boolean validOutcome = switch (e.status()) {
            case "NO_EFFECT" -> journal.closedAt() != null && journal.effectId() == null;
            case "EFFECT_FOUND" -> journal.closedAt() != null && journal.effectId() != null && !journal.effectId().isBlank();
            case "EFFECT_UNRESOLVED" -> journal.closedAt() == null && journal.effectId() == null;
            default -> false;
        };
        if (scope == null || !scope.equals(e.entityId()) || !validOutcome
                || journal.id() == null || journal.id().isBlank() || journal.generation() < 1
                || journal.generation() > saga.claim().generation()
                || !(capture && "payment-service".equals(e.sourceService()) && e.attemptId() != null && e.resourceId() == null
                     || inventory && "inventory-service".equals(e.sourceService()) && e.attemptId() == null)
                || !("closure:" + e.sourceService() + ":" + e.operation() + ":" + e.commandId() + ":" + scope + ":v1")
                    .equals(journal.key())) {
            throw new IllegalArgumentException("Invalid closure identity, generation or journal outcome");
        }
        boolean matches = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_intents i JOIN sagas s ON s.saga_id=i.saga_id
                    JOIN orders o ON o.order_id=s.order_id WHERE i.intent_id=? AND s.order_id=?
                      AND i.hash_schema_version<>'legacy-pre-v006'
                      AND (CASE WHEN ? THEN COALESCE(i.dispatch_generation,
                            CASE WHEN i.dispatch_authorized_at IS NULL THEN i.issued_generation END)
                          ELSE i.issued_generation END)<=?
                      AND (i.operation='CAPTURE' OR (i.operation='CANCEL' AND o.order_id=?)
                           OR (i.operation IN ('RESERVE','COMMIT') AND o.reservation_id=?
                             AND i.request_payload->>'reservationId'=o.reservation_id)))
                """, Boolean.class, e.intentId(), orderId, "NO_EFFECT".equals(e.status()), journal.generation(),
                scope, scope));
        if (!matches) throw new IllegalArgumentException("Closure does not cover the original dispatch identity");
        return insertEvidenceLocked(orderId, e, journal, saga, wireIdentity);
    }

    private boolean insertEvidenceLocked(String orderId, Evidence e, ClosureJournal journal, LockedSaga s,
            boolean wireIdentity) {
        String conflictTarget = wireIdentity ? """
                ON CONFLICT (source_service COLLATE "C", (payload -> '_envelope' ->> 'evidenceId') COLLATE "C")
                WHERE jsonb_typeof(payload -> '_envelope' -> 'evidenceId') = 'string' DO NOTHING
                """ : "ON CONFLICT (source_service,operation,entity_id,evidence_version) DO NOTHING";
        int inserted = jdbc.update("""
                INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                    intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,observed_at,verified_at,
                    command_id,resource_id,command_payload_hash,evidence_hash,reason_code,amount,currency,received_at,
                    closure_id,closure_key,closure_generation,closure_closed_at,closure_effect_id)
                SELECT ?,?,?,?,?,?,i.intent_id,i.payment_attempt_id,?,CAST(? AS jsonb),?,?,?,?,?,?,?,?,?,?,?,?,
                    ?,?,?,?,?
                FROM saga_intents i WHERE i.intent_id=? AND i.saga_id=? AND i.command_id=? AND i.operation=?
                  AND i.payment_attempt_id IS NOT DISTINCT FROM ? AND i.payload_hash=?
                """ + conflictTarget, e.id(), orderId, e.sourceService(), e.operation(), e.entityId(), e.version(), e.status(),
                e.payload(), e.evidenceHash(), e.hashVersion(), Timestamp.from(e.observedAt()), s.now(), e.commandId(),
                e.resourceId(), e.commandHash(), e.evidenceHash(), e.reasonCode(), e.amount(), e.currency(), s.now(),
                journal == null ? null : journal.id(), journal == null ? null : journal.key(),
                journal == null ? null : journal.generation(),
                journal == null || journal.closedAt() == null ? null : Timestamp.from(journal.closedAt()),
                journal == null ? null : journal.effectId(),
                e.intentId(), s.id(), e.commandId(), e.operation(), e.attemptId(), e.commandHash());
        if (inserted == 1) return true;
        if (wireIdentity) throw new WireEvidenceRace();
        boolean replay = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM verified_evidence WHERE order_id=? AND source_service=? AND operation=?
                    AND entity_id=? AND evidence_version=? AND intent_id=? AND command_id=?
                    AND command_payload_hash=? AND evidence_hash=? AND closure_id IS NOT DISTINCT FROM ?
                    AND closure_key IS NOT DISTINCT FROM ? AND closure_generation IS NOT DISTINCT FROM ?
                    AND closure_closed_at IS NOT DISTINCT FROM ? AND closure_effect_id IS NOT DISTINCT FROM ?)
                """, Boolean.class, orderId, e.sourceService(), e.operation(), e.entityId(), e.version(),
                e.intentId(), e.commandId(), e.commandHash(), e.evidenceHash(),
                journal == null ? null : journal.id(), journal == null ? null : journal.key(),
                journal == null ? null : journal.generation(),
                journal == null || journal.closedAt() == null ? null : Timestamp.from(journal.closedAt()),
                journal == null ? null : journal.effectId()));
        if (!replay) throw new EvidenceConflictException();
        return false;
    }

    static final class WireEvidenceRace extends RuntimeException { }

    static final class EvidenceConflictException extends IllegalArgumentException {
        EvidenceConflictException() {
            super("Evidence identity or hash conflicts with persisted data");
        }
    }

    record CaptureResult(UUID attemptId, String status, String paymentId, BigDecimal amount, String currency) { }

    @Transactional
    public boolean applyCaptureEvidence(String orderId, UUID token, long generation, UUID evidenceId) {
        var guard = lock(orderId).filter(s -> s.claimable() && s.owns(token, generation));
        if (guard.isEmpty()) return false;
        return applyCaptureEvidenceLocked(orderId, guard.get(), evidenceId, false).isPresent();
    }

    Optional<CaptureResult> applyCaptureEvidenceLocked(String orderId, LockedSaga saga, UUID evidenceId, boolean late) {
        var results = jdbc.query("""
                SELECT a.attempt_id,e.status,e.payload->>'paymentId',e.amount,e.currency,e.payload->>'debitEvidence',
                       e.payload->>'retryable',e.reason_code,a.status
                FROM verified_evidence e
                JOIN payment_attempts a ON a.attempt_id=e.payment_attempt_id
                JOIN payment_obligations p ON p.obligation_id=a.obligation_id AND p.current_attempt_id=a.attempt_id
                JOIN orders o ON o.order_id=p.order_id
                JOIN saga_intents i ON i.intent_id=a.intent_id
                WHERE e.evidence_id=? AND e.order_id=? AND p.order_id=e.order_id AND i.saga_id=?
                  AND e.intent_id=i.intent_id AND e.command_id=a.command_id AND e.command_payload_hash=a.payload_hash
                  AND e.entity_id=a.attempt_id::text AND e.evidence_hash IS NOT NULL
                  AND e.operation='CAPTURE' AND e.source_service='payment-service'
                  AND a.amount=o.total_amount AND a.currency=o.currency
                  AND (? AND o.status='EXPIRED' AND e.status='SUCCEEDED'
                       OR NOT ? AND o.status IN ('PENDING','COMPENSATING','COMPENSATION_FAILED','EXPIRING'))
                  AND (p.successful_attempt_id IS NULL OR p.successful_attempt_id=a.attempt_id AND e.status='SUCCEEDED')
                  AND (a.status NOT IN ('SUCCEEDED','FAILED') OR (a.status=e.status
                    AND a.payment_id IS NOT DISTINCT FROM e.payload->>'paymentId'
                    AND a.debit_evidence IS NOT DISTINCT FROM e.payload->>'debitEvidence'
                    AND a.retryable=COALESCE(e.payload->>'retryable'='true',false)
                    AND a.reason_code IS NOT DISTINCT FROM e.reason_code))
                  AND (a.payment_id IS NULL OR a.payment_id=e.payload->>'paymentId')
                  AND ((e.status='SUCCEEDED' AND e.payload->>'debitEvidence'='POSTED'
                        AND e.amount=a.amount AND e.currency=a.currency AND e.payload->>'paymentId' IS NOT NULL)
                       OR (e.status='FAILED' AND e.payload->>'debitEvidence'='NO_DEBIT'
                           AND e.payload->>'retryable' IN ('true','false'))
                       OR (e.status='IN_PROGRESS' AND e.payload->>'debitEvidence' IS NULL
                           AND e.amount=a.amount AND e.currency=a.currency))
                """, (rs, n) -> new AppliedCapture(new CaptureResult(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getString(3), rs.getBigDecimal(4), rs.getString(5)), rs.getString(6),
                        "true".equals(rs.getString(7)), rs.getString(8), rs.getString(9)), evidenceId, orderId, saga.id(), late, late);
        if (results.isEmpty()) return Optional.empty();
        var applied = results.get(0);
        var result = applied.result();
        boolean isFinal = List.of("SUCCEEDED","FAILED").contains(result.status());
        boolean wasFinal = List.of("SUCCEEDED","FAILED").contains(applied.previousStatus());
        if (wasFinal && !late) return Optional.of(result);
        if (!wasFinal) requireOne(jdbc.update("""
                UPDATE payment_attempts SET status=?,debit_evidence=?,payment_id=?,retryable=?,reason_code=?,
                    final_at=?,updated_at=? WHERE attempt_id=?
                """, result.status(), applied.debit(), result.paymentId(), applied.retryable(), applied.reason(),
                isFinal ? saga.now() : null, saga.now(), result.attemptId()));
        boolean successful = "SUCCEEDED".equals(result.status());
        if (successful) {
            requireOne(jdbc.update("""
                    UPDATE payment_obligations SET successful_attempt_id=?,status='SATISFIED',
                        version=version+1,updated_at=? WHERE order_id=?
                    """, result.attemptId(), saga.now(), orderId));
        }
        if (!late) requireOne(jdbc.update("""
                UPDATE orders SET capture_status=?,capture_verified=?,payment_id=?,captured_amount=?,
                    captured_currency=?,updated_at=?,version=version+1 WHERE order_id=?
                """, result.status(), isFinal, result.paymentId(), successful ? result.amount() : null,
                successful ? result.currency() : null, saga.now(), orderId));
        return Optional.of(result);
    }

    private record AppliedCapture(CaptureResult result, String debit, boolean retryable, String reason,
            String previousStatus) { }

    public record Obligation(UUID id, String type, String ownerService, String entityId) { }

    public List<Obligation> findOpenObligations(String orderId) {
        return jdbc.query("""
                SELECT obligation_id,type,owner_service,related_entity_id FROM saga_obligations
                WHERE order_id=? AND status='OPEN' ORDER BY obligation_id
                """, (rs, n) -> new Obligation(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getString(4)), orderId);
    }

    @Transactional
    public boolean openObligation(String orderId, UUID token, long generation, Obligation obligation) {
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)).map(s ->
                jdbc.update("""
                        INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id,opened_at)
                        VALUES (?,?,?,?,?,?,?) ON CONFLICT(order_id,type,related_entity_id) DO NOTHING
                        """, obligation.id(), s.id(), orderId, obligation.type(), obligation.ownerService(),
                        obligation.entityId(), s.now()) == 1).orElse(false);
    }

    boolean ensureOpenCompensationObligation(LockedSaga saga, String orderId, String type, String owner, String entity) {
        var matching = jdbc.query("""
                SELECT saga_id=? AND order_id=? AND type=? AND owner_service=?
                    AND related_entity_id=? AND status='OPEN' AS compatible
                FROM saga_obligations WHERE (saga_id=? OR order_id=?)
                  AND (CASE WHEN ?='PAYMENT_REFUND' THEN type='PAYMENT_REFUND'
                            ELSE type IN ('INVENTORY_CANCEL','INVENTORY_RELEASE','INVENTORY_UNDO_COMMIT') END)
                LIMIT 2
                """, (rs, row) -> rs.getBoolean("compatible"),
                saga.id(), orderId, type, owner, entity, saga.id(), orderId, type);
        if (!matching.isEmpty()) return matching.size() == 1 && matching.get(0);
        requireOne(jdbc.update("""
                INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id,opened_at)
                VALUES (?,?,?,?,?,?,?)
                """, UUID.randomUUID(), saga.id(), orderId, type, owner, entity, saga.now()));
        return true;
    }

    boolean hasOpenCompensationBinding(LockedSaga saga, String orderId, UUID commandId, String key, String hash) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT count(*)=1 FROM saga_intents i JOIN saga_steps st ON st.intent_id=i.intent_id
                  AND st.saga_id=i.saga_id AND st.operation=i.operation AND st.command_id=i.command_id
                  AND st.idempotency_key=i.idempotency_key AND st.payload_hash=i.payload_hash
                  AND st.hash_schema_version=i.hash_schema_version AND st.request_payload=i.request_payload
                JOIN saga_obligations o ON o.saga_id=i.saga_id AND o.order_id=? AND o.status='OPEN'
                  AND o.type=CASE WHEN i.operation='REFUND' THEN 'PAYMENT_REFUND' ELSE 'INVENTORY_'||i.operation END
                  AND o.owner_service=CASE WHEN i.operation='REFUND' THEN 'payment-service' ELSE 'inventory-service' END
                  AND o.related_entity_id=CASE i.operation WHEN 'CANCEL' THEN i.request_payload->>'orderId'
                      WHEN 'REFUND' THEN i.request_payload->>'paymentId' ELSE i.request_payload->>'reservationId' END
                WHERE i.saga_id=? AND i.command_id=? AND i.idempotency_key=? AND i.payload_hash=?
                  AND i.request_payload->>'orderId'=? AND i.hash_schema_version='canonical-v1'
                  AND (i.operation<>'UNDO_COMMIT' OR i.request_payload->>'undoId' IS NOT NULL)
                  AND (i.operation<>'REFUND' OR i.payment_attempt_id IS NOT NULL)
                """, Boolean.class, orderId, saga.id(), commandId, key, hash, orderId));
    }

    // Each checklist type has a distinct operation, final outcome and identity.
    @Transactional
    public boolean closeObligation(String orderId, UUID token, long generation, UUID obligationId, UUID evidenceId) {
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)).map(s ->
                jdbc.update("""
                        UPDATE saga_obligations o SET status='CLOSED',closed_at=? WHERE o.obligation_id=?
                        AND o.saga_id=? AND o.order_id=? AND o.status='OPEN'
                        AND (NOT ? OR o.type='CAPTURE_CLOSURE')
                        AND EXISTS (
                            SELECT 1 FROM covered_order_evidence e JOIN saga_intents i ON i.intent_id=e.intent_id
                            WHERE e.evidence_id=? AND e.order_id=o.order_id AND i.saga_id=o.saga_id
                              AND e.operation=i.operation AND e.command_id=i.command_id
                              AND e.command_payload_hash=i.payload_hash
                              AND e.source_service=o.owner_service AND (o.type='PAYMENT_REFUND' OR e.entity_id=o.related_entity_id)
                              AND e.evidence_hash IS NOT NULL AND (
                                (o.type='INVENTORY_RELEASE' AND e.source_service='inventory-service'
                                    AND e.operation='RELEASE' AND e.status='RELEASED' AND e.resource_id=o.related_entity_id)
                                OR (o.type='INVENTORY_UNDO_COMMIT' AND e.source_service='inventory-service'
                                    AND e.operation='UNDO_COMMIT' AND e.status='RELEASED' AND e.resource_id=o.related_entity_id
                                    AND i.request_payload->>'commitId'=e.payload->>'commitId'
                                    AND EXISTS (SELECT 1 FROM verified_evidence c JOIN saga_intents ci ON ci.intent_id=c.intent_id
                                        WHERE c.order_id=o.order_id AND ci.saga_id=o.saga_id AND ci.operation='COMMIT'
                                          AND c.operation=ci.operation AND c.command_id=ci.command_id
                                          AND c.command_payload_hash=ci.payload_hash AND c.evidence_hash IS NOT NULL
                                          AND c.source_service='inventory-service' AND c.status='COMMITTED'
                                          AND c.resource_id=o.related_entity_id AND c.entity_id=o.related_entity_id
                                          AND c.payload->>'commitId'=e.payload->>'commitId'))
                                OR (o.type='INVENTORY_CANCEL' AND e.source_service='inventory-service'
                                    AND e.operation='CANCEL' AND e.status='CANCELLATION_RECORDED' AND e.resource_id=o.order_id)
                                OR (o.type='PAYMENT_REFUND' AND e.source_service='payment-service'
                                    AND e.operation='REFUND' AND e.status='SUCCEEDED'
                                    AND e.payment_attempt_id=i.payment_attempt_id
                                    AND e.payload->>'paymentId'=o.related_entity_id AND e.resource_id=o.related_entity_id
                                    AND e.payload->>'refundId'=e.entity_id
                                    AND EXISTS (SELECT 1 FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                                        WHERE p.order_id=o.order_id AND a.payment_id=o.related_entity_id
                                          AND p.successful_attempt_id=a.attempt_id AND a.attempt_id=i.payment_attempt_id
                                          AND a.status='SUCCEEDED' AND a.debit_evidence='POSTED'
                                          AND a.amount=e.amount AND a.currency=e.currency))
                                OR (o.type='CAPTURE_CLOSURE' AND e.source_service='payment-service'
                                    AND e.operation='CAPTURE' AND e.status='NO_EFFECT' AND e.closure_closed_at IS NOT NULL
                                    AND e.closure_generation>=COALESCE(i.dispatch_generation,
                                        CASE WHEN i.dispatch_authorized_at IS NULL
                                          AND i.hash_schema_version<>'legacy-pre-v006' THEN i.issued_generation END)
                                    AND e.payment_attempt_id::text=o.related_entity_id)
                                OR (o.type='RESERVE_CLOSURE' AND e.source_service='inventory-service'
                                    AND e.operation='RESERVE' AND e.status='NO_EFFECT' AND e.closure_closed_at IS NOT NULL
                                    AND e.closure_generation>=COALESCE(i.dispatch_generation,
                                        CASE WHEN i.dispatch_authorized_at IS NULL
                                          AND i.hash_schema_version<>'legacy-pre-v006' THEN i.issued_generation END) AND e.resource_id=o.related_entity_id)
                                OR (o.type='COMMIT_CLOSURE' AND e.source_service='inventory-service'
                                    AND e.operation='COMMIT' AND e.status='NO_EFFECT' AND e.closure_closed_at IS NOT NULL
                                    AND e.closure_generation>=COALESCE(i.dispatch_generation,
                                        CASE WHEN i.dispatch_authorized_at IS NULL
                                          AND i.hash_schema_version<>'legacy-pre-v006' THEN i.issued_generation END) AND e.resource_id=o.related_entity_id)
                              ))
                        """, s.now(), obligationId, s.id(), orderId, captureResolution(s.id()).unresolved(), evidenceId) == 1).orElse(false);
    }
}
