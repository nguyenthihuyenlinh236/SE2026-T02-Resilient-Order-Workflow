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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
public class SagaPersistenceRepository {
    private final JdbcTemplate jdbc;

    public SagaPersistenceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
                    ON p.obligation_id=a.obligation_id AND p.current_attempt_id=a.attempt_id
                WHERE p.order_id=? FOR UPDATE OF a
                """, orderId);
        jdbc.queryForList("SELECT intent_id FROM saga_intents WHERE saga_id=? ORDER BY intent_id FOR UPDATE", locked.id());
        jdbc.queryForList("SELECT evidence_id FROM verified_evidence WHERE order_id=? ORDER BY evidence_id FOR UPDATE", orderId);
        jdbc.queryForList("SELECT obligation_id FROM saga_obligations WHERE saga_id=? ORDER BY obligation_id FOR UPDATE", locked.id());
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
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)).map(s -> {
            insertIntent(s, intent);
            return true;
        }).orElse(false);
    }

    private void insertIntent(LockedSaga s, Intent intent) {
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
        var ordinals = jdbc.query("""
                SELECT COALESCE(a.ordinal,0)+1 FROM payment_obligations p
                JOIN orders o ON o.order_id=p.order_id
                LEFT JOIN payment_attempts a ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                WHERE o.order_id=? AND p.obligation_id=? AND p.current_attempt_id IS NOT DISTINCT FROM ?
                  AND p.status='OPEN' AND p.successful_attempt_id IS NULL AND o.status='PENDING' AND o.expire_at>?
                  AND o.capture_status NOT IN ('UNKNOWN','IN_PROGRESS')
                  AND o.owner_principal_id IS NOT NULL AND p.owner_principal_id=o.owner_principal_id
                  AND o.consent_status='VERIFIED' AND o.reservation_status='RESERVED' AND o.reservation_verified
                  AND (a.attempt_id IS NULL AND o.capture_status='NOT_STARTED'
                       OR a.status='FAILED' AND a.retryable AND a.debit_evidence='NO_DEBIT')
                """, (rs, n) -> rs.getInt(1), orderId, obligationId, expectedAttemptId, s.now());
        if (ordinals.isEmpty()) return false;
        insertIntent(s, intent);
        requireOne(jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency,created_at,updated_at)
                SELECT ?,?,?,?,?,?,?,?,total_amount,currency,?,? FROM orders WHERE order_id=?
                """, newAttemptId, obligationId, ordinals.get(0), intent.commandId(), intent.id(), intent.key(),
                intent.hash(), intent.hashVersion(), s.now(), s.now(), orderId));
        requireOne(jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", newAttemptId, intent.id()));
        requireOne(jdbc.update("""
                UPDATE payment_obligations SET current_attempt_id=?,version=version+1,updated_at=? WHERE obligation_id=?
                """, newAttemptId, s.now(), obligationId));
        return true;
    }

    public record Evidence(UUID id, UUID intentId, UUID commandId, UUID attemptId, String resourceId,
            String sourceService, String operation, String entityId, String version, String status,
            String payload, String commandHash, String evidenceHash, String hashVersion,
            String reasonCode, BigDecimal amount, String currency, Instant observedAt) { }

    // Only for evidence already authenticated/validated by the owner-facing caller.
    // Evidence can arrive after takeover; append/dedupe without changing claim or pointer.
    @Transactional
    public boolean recordVerifiedEvidence(String orderId, Evidence e) {
        var s = lock(orderId).orElseThrow(() -> new IllegalArgumentException("Unknown Order Saga"));
        int inserted = jdbc.update("""
                INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                    intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,observed_at,verified_at,
                    command_id,resource_id,command_payload_hash,evidence_hash,reason_code,amount,currency,received_at)
                SELECT ?,?,?,?,?,?,i.intent_id,i.payment_attempt_id,?,CAST(? AS jsonb),?,?,?,?,?,?,?,?,?,?,?,?
                FROM saga_intents i WHERE i.intent_id=? AND i.saga_id=? AND i.command_id=? AND i.operation=?
                  AND i.payment_attempt_id IS NOT DISTINCT FROM ? AND i.payload_hash=?
                ON CONFLICT (source_service,operation,entity_id,evidence_version) DO NOTHING
                """, e.id(), orderId, e.sourceService(), e.operation(), e.entityId(), e.version(), e.status(),
                e.payload(), e.evidenceHash(), e.hashVersion(), Timestamp.from(e.observedAt()), s.now(), e.commandId(),
                e.resourceId(), e.commandHash(), e.evidenceHash(), e.reasonCode(), e.amount(), e.currency(), s.now(),
                e.intentId(), s.id(), e.commandId(), e.operation(), e.attemptId(), e.commandHash());
        if (inserted == 1) return true;
        boolean replay = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM verified_evidence WHERE order_id=? AND source_service=? AND operation=?
                    AND entity_id=? AND evidence_version=? AND intent_id=? AND command_id=?
                    AND command_payload_hash=? AND evidence_hash=?)
                """, Boolean.class, orderId, e.sourceService(), e.operation(), e.entityId(), e.version(),
                e.intentId(), e.commandId(), e.commandHash(), e.evidenceHash()));
        if (!replay) throw new IllegalArgumentException("Evidence identity or hash conflicts with persisted data");
        return false;
    }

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

    // The caller decides whether authoritative evidence satisfies the obligation
    // type. This primitive fences the write and checks ownership of the evidence.
    @Transactional
    public boolean closeObligation(String orderId, UUID token, long generation, UUID obligationId, UUID evidenceId) {
        return lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)).map(s ->
                jdbc.update("""
                        UPDATE saga_obligations o SET status='CLOSED',closed_at=? WHERE o.obligation_id=?
                        AND o.saga_id=? AND o.order_id=? AND o.status='OPEN' AND EXISTS (
                            SELECT 1 FROM verified_evidence e WHERE e.evidence_id=? AND e.order_id=o.order_id
                              AND e.source_service=o.owner_service AND e.entity_id=o.related_entity_id
                              AND e.evidence_hash IS NOT NULL
                              AND e.status IN ('SUCCEEDED','COMMITTED','RELEASED','REJECTED','NO_EFFECT',
                                 'CANCELLATION_RECORDED'))
                        """, s.now(), obligationId, s.id(), orderId, evidenceId) == 1).orElse(false);
    }
}
