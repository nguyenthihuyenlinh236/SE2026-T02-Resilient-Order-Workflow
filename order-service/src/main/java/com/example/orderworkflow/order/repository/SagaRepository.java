package com.example.orderworkflow.order.repository;

import java.sql.Timestamp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.example.orderworkflow.order.repository.SagaRecords.Attempt;
import com.example.orderworkflow.order.repository.SagaRecords.Saga;
import com.example.orderworkflow.order.repository.SagaRecords.SagaStep;

@Repository
public class SagaRepository {
    private final JdbcTemplate jdbc;

    private final SagaPersistenceRepository persistence;

    private final OrderStateRepository orders;
    private final ObjectMapper json;
    private final int sendBudget;
    private final long lockTimeoutMillis;

    public SagaRepository(JdbcTemplate jdbc, SagaPersistenceRepository persistence, OrderStateRepository orders,
            ObjectMapper json, @Value("${order.dispatch.send-budget:5}") int sendBudget,
            @Value("${order.dispatch.lock-timeout:1s}") Duration lockTimeout) {
        this.jdbc = jdbc;
        this.persistence = persistence;
        this.orders = orders;
        this.json = json;
        if (sendBudget < 1) throw new IllegalArgumentException("Dispatch send budget must be positive");
        this.sendBudget = sendBudget;
        this.lockTimeoutMillis = lockTimeout.toMillis();
        if (lockTimeoutMillis < 1) throw new IllegalArgumentException("Dispatch lock timeout must be positive");
    }

    public UUID insertSaga(String orderId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch,current_operation) "
                + "VALUES (?,?,'RUNNING','SUCCESS','RESERVE')", id, orderId);
        return id;
    }

    // Create initializes branch permission. SEND and Gate still require a live claim and dispatch right.
    @Transactional(propagation = Propagation.MANDATORY)
    public void bootstrapReserve(String orderId, String owner, String reservationId, String storeId,
            List<Map<String, Object>> items) {
        var saga = persistence.lock(orderId)
                .orElseThrow(() -> new IllegalStateException("Reserve bootstrap requires an Order and Saga"));
        int initialized = jdbc.update("""
                UPDATE sagas s SET forward_dispatch_open=TRUE
                FROM orders o JOIN users u ON u.principal_id=o.owner_principal_id
                WHERE s.saga_id=? AND s.order_id=o.order_id AND o.order_id=? AND o.owner_principal_id=?
                    AND o.xmin=pg_current_xact_id()::xid AND s.xmin=pg_current_xact_id()::xid
                    AND u.status='ACTIVE' AND 'CUSTOMER'=ANY(u.roles)
                    AND o.status='PENDING' AND o.consent_status='VERIFIED'
                    AND o.reservation_id=? AND o.store_id=?
                    AND s.status='RUNNING' AND s.branch='SUCCESS' AND s.current_operation='RESERVE'
                    AND s.generation=0 AND s.claim_token IS NULL AND s.lease_until IS NULL
                    AND NOT s.forward_dispatch_open
                    AND NOT EXISTS (SELECT 1 FROM saga_intents i WHERE i.saga_id=s.saga_id)
                    AND NOT EXISTS (SELECT 1 FROM saga_steps st WHERE st.saga_id=s.saga_id)
                """, saga.id(), orderId, owner, reservationId, storeId);
        if (initialized != 1) {
            throw new IllegalStateException("Reserve bootstrap is no longer available");
        }

        UUID intentId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        var preimage = json.createObjectNode()
                .put("operation", "RESERVE").put("orderId", orderId).put("reservationId", reservationId)
                .put("storeId", storeId).put("intentId", intentId.toString());
        preimage.set("items", json.valueToTree(items));
        persistence.insertIntent(saga, new SagaPersistenceRepository.Intent(intentId, "RESERVE", commandId,
                "reserve:" + orderId + ":v1", CanonicalJson.encode(preimage), CanonicalJson.sha256(preimage),
                "canonical-v1"));
    }

    public Optional<Saga> findByOrderId(String orderId) {
        return jdbc.query("SELECT * FROM sagas WHERE order_id=?", (rs, n) -> saga(rs), orderId)
                .stream().findFirst();
    }

    public Optional<Saga> findById(UUID sagaId) {
        return jdbc.query("SELECT * FROM sagas WHERE saga_id=?", (rs, n) -> saga(rs), sagaId)
                .stream().findFirst();
    }

    public Optional<SagaStep> findStep(UUID stepId) {
        return jdbc.query("SELECT * FROM saga_steps WHERE step_id=?", (rs, n) -> step(rs), stepId)
                .stream().findFirst();
    }

    public List<SagaStep> findSteps(UUID sagaId) {
        return jdbc.query("SELECT * FROM saga_steps WHERE saga_id=? ORDER BY created_at,step_id",
                (rs, n) -> step(rs), sagaId);
    }

    public List<Saga> findUnfinished() {
        return jdbc.query("SELECT * FROM sagas WHERE status<>'COMPLETED' ORDER BY updated_at,saga_id",
                (rs, n) -> saga(rs));
    }

    public List<Saga> findByStatus(String status) {
        return jdbc.query("SELECT * FROM sagas WHERE status=? ORDER BY updated_at,saga_id",
                (rs, n) -> saga(rs), status);
    }

    public record ForwardClaim(String orderId, SagaPersistenceRepository.Claim claim) { }

    public record ForwardWork(UUID stepId, UUID evidenceId) { }

    // Choose the current stage before checking whether it has work. Historical stages cannot win.
    private static final String FORWARD_STAGE = """
                FROM orders o JOIN sagas s USING(order_id)
                JOIN LATERAL (
                    SELECT i.* FROM saga_intents i WHERE i.saga_id=s.saga_id
                      AND (i.operation IN ('RESERVE','COMMIT') OR (i.operation='CAPTURE' AND EXISTS (
                        SELECT 1 FROM payment_obligations p WHERE p.order_id=o.order_id
                          AND p.current_attempt_id=i.payment_attempt_id)))
                    ORDER BY CASE i.operation WHEN 'COMMIT' THEN 2 WHEN 'CAPTURE' THEN 1 ELSE 0 END DESC,
                        i.created_at DESC,i.intent_id LIMIT 1
                ) i ON TRUE
                JOIN saga_steps st ON st.intent_id=i.intent_id AND st.saga_id=s.saga_id
                LEFT JOIN LATERAL (
                    SELECT e.evidence_id FROM verified_evidence e
                    WHERE i.dispatch_generation IS NOT NULL
                      AND e.order_id=o.order_id AND e.intent_id=i.intent_id AND e.operation=i.operation
                      AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                      AND e.evidence_hash IS NOT NULL
                      AND ((e.operation='RESERVE' AND e.source_service='inventory-service'
                              AND e.status IN ('RESERVED','REJECTED'))
                        OR (e.operation='COMMIT' AND e.source_service='inventory-service' AND e.status='COMMITTED')
                        OR (e.operation='CAPTURE' AND e.source_service='payment-service'
                              AND e.payment_attempt_id=i.payment_attempt_id AND e.status IN ('SUCCEEDED','FAILED')))
                    ORDER BY e.verified_at DESC,e.evidence_id LIMIT 1
                ) proof ON TRUE
                """;

    private static final String FIRST_FORWARD_SEND = """
                i.status='AUTHORIZED' AND i.dispatch_generation IS NULL AND st.status='NOT_STARTED'
                  AND st.attempt_count=0 AND st.next_attempt_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM saga_attempts sent
                      WHERE sent.step_id=st.step_id AND sent.kind='SEND')
                """;

    private static final String FORWARD_CLAIM_CANDIDATE = """
                SELECT o.order_id, st.step_id, i.intent_id, s.claim_token, s.generation,
                       proof.evidence_id
                """ + FORWARD_STAGE + """
                WHERE o.status='PENDING' AND s.status='RUNNING' AND s.branch='SUCCESS'
                  AND s.forward_dispatch_open AND i.hash_schema_version='canonical-v1'
                  AND st.retry_revision IS NULL
                  AND NOT EXISTS (SELECT 1 FROM saga_steps recovery WHERE recovery.saga_id=s.saga_id
                      AND recovery.retry_revision IS NOT NULL AND (recovery.retry_phase IS NOT NULL
                          OR recovery.retry_in_flight IS NOT NULL OR recovery.retry_waiter IS NOT NULL))
                  AND ((s.claim_token IS NULL AND i.operation='RESERVE' AND (
                """ + FIRST_FORWARD_SEND + """
                      )) OR (s.claim_token IS NOT NULL AND (
                """ + FIRST_FORWARD_SEND + """
                          OR (st.attempt_count>0 AND proof.evidence_id IS NOT NULL
                              AND NOT EXISTS (SELECT 1 FROM payment_attempts a
                                  WHERE a.attempt_id=i.payment_attempt_id AND a.status='FAILED' AND a.retryable)
                              AND EXISTS (SELECT 1 FROM saga_attempts sent
                                  WHERE sent.step_id=st.step_id AND sent.kind='SEND')))))
                """;

    private record ForwardCandidate(String orderId, UUID stepId, UUID intentId, UUID token,
            long generation, UUID evidenceId) { }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public Optional<ForwardClaim> claimNextForward(Duration lease) {
        applyLockTimeout();
        var observed = jdbc.query(FORWARD_CLAIM_CANDIDATE + """
                AND o.expire_at>clock_timestamp()
                AND (s.claim_token IS NULL OR s.lease_until<=clock_timestamp())
                ORDER BY o.expire_at,o.order_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED
                """, SagaRepository::forwardCandidate).stream().findFirst();
        if (observed.isEmpty()) return Optional.empty();
        var candidate = observed.get();
        var locked = persistence.lock(candidate.orderId(), candidate.stepId());
        if (locked.isEmpty()) return Optional.empty();
        var saga = locked.get();
        var current = jdbc.query(FORWARD_CLAIM_CANDIDATE + """
                AND o.order_id=? AND o.expire_at>? AND (s.claim_token IS NULL OR s.lease_until<=?)
                """, SagaRepository::forwardCandidate, candidate.orderId(), saga.now(), saga.now()).stream().findFirst();
        if (current.isEmpty() || !candidate.equals(current.get())) return Optional.empty();
        // The fresh selection above was made after all canonical locks, including the step.
        // replaceClaim performs the generation CAS on the locked Saga.
        if (candidate.evidenceId() == null) {
            var dispatch = findDispatch(candidate.stepId(), saga, DispatchMode.FIRST_FORWARD);
            if (dispatch.isEmpty()) return Optional.empty();
            var work = dispatch.get();
            if (!orders.permitsDispatch(candidate.orderId(), saga, work.operation(), work.intentId(),
                    work.attemptId(), work.payload())) return Optional.empty();
        }
        return Optional.of(new ForwardClaim(candidate.orderId(), persistence.replaceClaim(saga, UUID.randomUUID(), lease)));
    }

    private static ForwardCandidate forwardCandidate(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new ForwardCandidate(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class), rs.getLong(5), rs.getObject(6, UUID.class));
    }

    /** Advisory liveness for the caller's exact handle. SEND and progression still recheck under locks. */
    @Transactional(readOnly = true, timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public boolean isLiveForwardClaim(ForwardClaim handle) {
        var claim = handle.claim();
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM orders o JOIN sagas s USING(order_id)
                    WHERE o.order_id=? AND o.status='PENDING' AND o.expire_at>clock_timestamp()
                      AND s.status='RUNNING' AND s.branch='SUCCESS' AND s.forward_dispatch_open
                      AND s.claim_token=? AND s.generation=? AND s.lease_until>clock_timestamp()
                )
                """, Boolean.class, handle.orderId(), claim.token(), claim.generation()));
    }

    // Pick the latest forward stage before looking for proof. Earlier stages stay in the journal.
    // Both applying Evidence and authorizing SEND recheck authority under the Order lock.
    public Optional<ForwardWork> findForwardWork(String orderId, SagaPersistenceRepository.Claim claim) {
        return jdbc.query("""
                SELECT st.step_id,proof.evidence_id
                """ + FORWARD_STAGE + """
                WHERE o.order_id=? AND o.status='PENDING' AND o.expire_at>clock_timestamp()
                  AND s.status='RUNNING' AND s.branch='SUCCESS' AND s.forward_dispatch_open
                  AND s.claim_token=? AND s.generation=? AND s.lease_until>clock_timestamp()
                  AND i.hash_schema_version='canonical-v1'
                  AND (proof.evidence_id IS NOT NULL OR (st.retry_revision IS NULL
                       AND i.status='AUTHORIZED' AND st.status='NOT_STARTED'
                       AND st.attempt_count=0 AND st.next_attempt_at IS NULL))
                """, (rs, row) -> new ForwardWork(rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class)), orderId, claim.token(), claim.generation()).stream().findFirst();
    }

    public List<SagaStep> findRetryable(int limit) {
        return jdbc.query("""
                SELECT st.* FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id
                JOIN sagas s ON s.saga_id=st.saga_id
                WHERE st.retry_revision IS NULL AND st.status IN ('NOT_STARTED','IN_PROGRESS')
                  AND (st.next_attempt_at IS NULL OR st.next_attempt_at<=clock_timestamp())
                  AND (st.attempt_count=0 OR (st.failure_class='TRANSIENT' AND st.next_attempt_at IS NOT NULL))
                  AND st.attempt_count<?
                  AND (i.status='AUTHORIZED' OR
                       (i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation<=s.generation))
                  AND s.lease_until>clock_timestamp() AND s.status<>'COMPLETED'
                  AND (i.operation NOT IN ('RESERVE','CAPTURE','COMMIT') OR s.forward_dispatch_open)
                ORDER BY st.next_attempt_at NULLS FIRST,st.created_at LIMIT ?
                """, (rs, n) -> step(rs), sendBudget, limit);
    }

    public List<SagaStep> findReconciliationDue(int limit) {
        return jdbc.query("SELECT * FROM saga_steps WHERE retry_revision IS NULL AND status IN ('UNKNOWN','IN_PROGRESS') "
                + "AND next_query_at<=clock_timestamp() ORDER BY next_query_at LIMIT ?",
                (rs, n) -> step(rs), limit);
    }

    public List<SagaStep> findExpiredLeases(int limit) {
        return jdbc.query("SELECT st.* FROM saga_steps st JOIN sagas s USING(saga_id) "
                + "WHERE s.claim_token IS NOT NULL AND s.status<>'COMPLETED' "
                + "AND s.lease_until<=clock_timestamp() ORDER BY s.lease_until,st.step_id LIMIT ?",
                (rs, n) -> step(rs), limit);
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public UUID insertAttempt(UUID stepId, String kind, UUID token, long generation) {
        if (!"SEND".equals(kind)) {
            throw new IllegalArgumentException("QUERY requires an enrolled durable retry slot");
        }
        return insertUnenrolledSend(stepId, token, generation, DispatchMode.LEGACY);
    }

    @Transactional(timeoutString = "${order.dispatch.transaction-timeout-seconds:5}")
    public UUID insertFirstForwardSend(UUID stepId, UUID token, long generation) {
        return insertUnenrolledSend(stepId, token, generation, DispatchMode.FIRST_FORWARD);
    }

    private UUID insertUnenrolledSend(UUID stepId, UUID token, long generation, DispatchMode mode) {
        if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
            throw new IllegalStateException("SEND authorization must commit before returning to the caller");
        }
        applyLockTimeout();
        var saga = lockStepOwner(stepId, token, generation)
                .orElseThrow(() -> new IllegalStateException("Stale Saga claim"));
        Timestamp now = saga.now();
        UUID id = UUID.randomUUID();
        Dispatch dispatch = findDispatch(stepId, saga, mode).orElseThrow(() ->
                new IllegalStateException("Intent has no current dispatch right"));
        if (!orders.permitsDispatch(dispatch.orderId(), saga, dispatch.operation(), dispatch.intentId(),
                dispatch.attemptId(), dispatch.payload())) {
            throw new IllegalStateException("Intent has no current dispatch right");
        }
        int updated = jdbc.update("""
                UPDATE saga_intents SET dispatch_generation=?,status='DISPATCH_AUTHORIZED',
                    dispatch_authorized_at=?,updated_at=? WHERE intent_id=?
                """, generation, now, now, dispatch.intentId());
        if (updated != 1) throw new IllegalStateException("Dispatch intent disappeared");
        int sequenceNo = jdbc.queryForObject("""
                UPDATE saga_steps SET attempt_count=attempt_count+1,saga_generation=?,next_attempt_at=NULL,
                    updated_at=? WHERE step_id=? RETURNING attempt_count
                """, Integer.class, generation, now, stepId);
        jdbc.update("INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at) VALUES (?,?,?,?,?)",
                id, stepId, "SEND", sequenceNo, now);
        jdbc.update("""
                INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,action,new_state,correlation_id,happened_at)
                SELECT gen_random_uuid(),st.saga_id,?,'WORKER','SEND_AUTHORIZED',
                    jsonb_build_object('intentId',?::text,'sendAttemptId',?::text,
                        'operation',st.operation,'generation',?::bigint,'sequenceNo',?::integer),
                    st.correlation_id,?
                FROM saga_steps st WHERE st.step_id=?
                """, dispatch.orderId(), dispatch.intentId(), id, generation, sequenceNo, now, stepId);
        return id;
    }

    record Dispatch(String orderId, UUID intentId, String operation, UUID attemptId, JsonNode payload) {}

    private enum DispatchMode { FIRST_FORWARD, LEGACY, DURABLE_SLOT }

    Optional<Dispatch> findDurableDispatch(UUID stepId, SagaPersistenceRepository.LockedSaga saga) {
        return findDispatch(stepId, saga, DispatchMode.DURABLE_SLOT);
    }

    private Optional<Dispatch> findDispatch(UUID stepId, SagaPersistenceRepository.LockedSaga saga,
            DispatchMode mode) {
        return jdbc.query("""
                SELECT s.order_id,i.intent_id,i.operation,i.payment_attempt_id,i.request_payload
                FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id JOIN sagas s ON st.saga_id=s.saga_id
                WHERE st.step_id=? AND st.saga_id=? AND i.saga_id=st.saga_id AND i.hash_schema_version='canonical-v1'
                  AND (i.status='AUTHORIZED' OR (i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation<=s.generation))
                  AND (st.retry_revision IS NOT NULL)=?
                  AND st.status IN ('NOT_STARTED','IN_PROGRESS') AND st.attempt_count<?
                  AND (NOT ? OR (i.operation IN ('RESERVE','CAPTURE','COMMIT') AND i.status='AUTHORIZED'
                       AND st.status='NOT_STARTED' AND st.attempt_count=0 AND st.next_attempt_at IS NULL
                       AND i.dispatch_generation IS NULL AND NOT EXISTS (SELECT 1 FROM saga_attempts sent
                           WHERE sent.step_id=st.step_id AND sent.kind='SEND')))
                  AND (st.next_attempt_at IS NULL OR st.next_attempt_at<=?)
                  AND (st.attempt_count=0 OR (st.failure_class='TRANSIENT' AND st.next_attempt_at IS NOT NULL))
                  AND NOT EXISTS (SELECT 1 FROM verified_evidence e WHERE e.intent_id=i.intent_id
                    AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                    AND e.evidence_hash IS NOT NULL AND e.status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED'))
                """, (rs, row) -> new Dispatch(rs.getString("order_id"), rs.getObject("intent_id", UUID.class),
                rs.getString("operation"), rs.getObject("payment_attempt_id", UUID.class),
                readPayload(rs.getString("request_payload"))), stepId, saga.id(),
                mode == DispatchMode.DURABLE_SLOT, sendBudget, mode == DispatchMode.FIRST_FORWARD, saga.now())
                .stream().findFirst();
    }

    private JsonNode readPayload(String payload) {
        try {
            return json.readTree(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("Persisted dispatch payload is invalid", invalid);
        }
    }

    private void applyLockTimeout() {
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, lockTimeoutMillis + "ms");
    }

    @Transactional
    public void markForwardSendUncertain(UUID stepId, UUID sendId, UUID token, long generation) {
        var guard = lockStepOwner(stepId, token, generation);
        if (guard.isEmpty()) return;
        var lock = guard.get();
        jdbc.update("""
                UPDATE saga_steps st SET status='UNKNOWN',failure_class='UNKNOWN',
                    unknown_since=COALESCE(st.unknown_since,?),next_query_at=?,updated_at=?
                FROM saga_attempts a
                WHERE st.step_id=? AND st.retry_revision IS NULL AND st.status IN ('NOT_STARTED','IN_PROGRESS')
                    AND a.attempt_id=? AND a.step_id=st.step_id AND a.sequence_no=st.attempt_count
                    AND a.kind='SEND'
                """, lock.now(), lock.now(), lock.now(), stepId, sendId);
    }

    public void finishAttempt(UUID attemptId, String outcome, String errorCode, String errorMessage) {
        jdbc.update("UPDATE saga_attempts SET finished_at=clock_timestamp(),outcome=?,error_code=?,error_message=? "
                + "WHERE attempt_id=? AND finished_at IS NULL AND slot_revision IS NULL", outcome, errorCode, errorMessage, attemptId);
    }

    public List<Attempt> findAttempts(UUID stepId) {
        return jdbc.query("SELECT * FROM saga_attempts WHERE step_id=? ORDER BY kind,sequence_no",
                (rs, n) -> new Attempt(rs.getObject("attempt_id", UUID.class),
                        rs.getObject("step_id", UUID.class), rs.getString("kind"), rs.getInt("sequence_no"),
                        instant(rs.getTimestamp("started_at")), instant(rs.getTimestamp("finished_at")),
                        rs.getString("outcome"), rs.getString("error_code"), rs.getString("error_message")), stepId);
    }

    @Transactional
    public int updateStep(UUID stepId, String expected, String target, String failureClass, String resultPayload,
            Instant nextAttemptAt, Instant unknownSince, Instant nextQueryAt, String error, UUID token, long generation) {
        var guard = lockStepOwner(stepId, token, generation);
        if (guard.isEmpty()) return 0;
        Timestamp now = guard.get().now();
        return jdbc.update("UPDATE saga_steps SET status=?,result_payload=CAST(? AS jsonb),next_attempt_at=?,"
                + "unknown_since=?,next_query_at=?,failure_class=?,last_error=?,updated_at=?,"
                + "completed_at=? "
                + "WHERE step_id=? AND retry_revision IS NULL AND status=? AND status NOT IN ('SUCCEEDED','FAILED')", target, resultPayload, ts(nextAttemptAt), ts(unknownSince),
                ts(nextQueryAt), failureClass, error, now, List.of("SUCCEEDED", "FAILED").contains(target) ? now : null, stepId, expected);
    }

    private Optional<SagaPersistenceRepository.LockedSaga> lockStepOwner(UUID stepId, UUID token, long generation) {
        return jdbc.query("SELECT s.order_id FROM saga_steps st JOIN sagas s USING(saga_id) WHERE st.step_id=?",
                (rs, n) -> rs.getString(1), stepId).stream().findFirst().flatMap(persistence::lock)
                .filter(s -> s.claimable() && s.owns(token, generation));
    }

    private static Saga saga(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Saga(rs.getObject("saga_id", UUID.class), rs.getString("order_id"), rs.getString("status"),
                rs.getString("branch"), rs.getString("current_operation"), rs.getString("last_error"),
                instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("updated_at")),
                instant(rs.getTimestamp("completed_at")), rs.getLong("version"));
    }

    private static SagaStep step(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new SagaStep(rs.getObject("step_id", UUID.class), rs.getObject("saga_id", UUID.class),
                rs.getString("operation"), rs.getObject("command_id", UUID.class), rs.getString("correlation_id"),
                rs.getString("idempotency_key"), rs.getString("request_payload"), rs.getString("payload_hash"),
                rs.getString("result_payload"), rs.getString("status"), rs.getInt("attempt_count"),
                instant(rs.getTimestamp("next_attempt_at")), instant(rs.getTimestamp("unknown_since")),
                rs.getInt("query_count"), rs.getInt("background_query_count"),
                instant(rs.getTimestamp("next_query_at")), rs.getObject("claim_token", UUID.class),
                instant(rs.getTimestamp("claimed_at")), instant(rs.getTimestamp("lease_until")),
                rs.getString("last_error"), instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")), instant(rs.getTimestamp("completed_at")));
    }

    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
    private static Timestamp ts(Instant value) { return value == null ? null : Timestamp.from(value); }
}
