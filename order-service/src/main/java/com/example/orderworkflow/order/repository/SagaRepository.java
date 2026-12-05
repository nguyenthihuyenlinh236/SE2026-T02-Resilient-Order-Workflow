package com.example.orderworkflow.order.repository;

import java.sql.Timestamp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import java.time.Instant;
import java.util.List;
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
            @Value("${order.dispatch.lock-timeout:1s}") java.time.Duration lockTimeout) {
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

    // Bootstrap belongs to the originating Create Order transaction. Subsequent
    // steps are inserted with their canonical intent, under Saga fencing.
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID insertInitialReserveStep(UUID sagaId, String correlationId, String key,
            String sagaPayload, String requestPayload) {
        var saga = findById(sagaId).flatMap(row -> persistence.lock(row.orderId()))
                .filter(row -> row.id().equals(sagaId) && row.claim().generation() == 0)
                .orElseThrow(() -> new IllegalStateException("Reserve bootstrap is no longer available"));
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,idempotency_key,
                    saga_payload,request_payload,payload_hash,status)
                SELECT ?,s.saga_id,'RESERVE',?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),
                    encode(sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')),'hex'),'NOT_STARTED'
                FROM sagas s JOIN orders o ON o.order_id=s.order_id
                WHERE s.saga_id=? AND s.status='RUNNING' AND s.branch='SUCCESS'
                    AND s.generation=0 AND s.claim_token IS NULL AND o.status='PENDING'
                    AND NOT EXISTS (SELECT 1 FROM saga_intents i WHERE i.saga_id=s.saga_id)
                """, id, UUID.randomUUID(),
                correlationId, key, sagaPayload, requestPayload, requestPayload, saga.id());
        if (inserted != 1) throw new IllegalStateException("Reserve bootstrap is no longer available");
        return id;
    }

    public Optional<Saga> findByOrderId(String orderId) {
        return jdbc.query("SELECT * FROM sagas WHERE order_id=?", (rs, n) -> saga(rs), orderId)
                .stream().findFirst();
    }

    public Optional<Saga> findById(UUID sagaId) {
        return jdbc.query("SELECT * FROM sagas WHERE saga_id=?", (rs, n) -> saga(rs), sagaId)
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

    public List<SagaStep> findRetryable(int limit) {
        return jdbc.query("""
                SELECT st.* FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id
                JOIN sagas s ON s.saga_id=st.saga_id
                WHERE st.status IN ('NOT_STARTED','IN_PROGRESS')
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
        return jdbc.query("SELECT * FROM saga_steps WHERE status IN ('UNKNOWN','IN_PROGRESS') "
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
        boolean send = "SEND".equals(kind);
        if (send) {
            if (!TransactionAspectSupport.currentTransactionStatus().isNewTransaction()) {
                throw new IllegalStateException("SEND authorization must commit before returning to the caller");
            }
            applyLockTimeout();
        }
        var guard = lockStepOwner(stepId, token, generation);
        if (guard.isEmpty()) throw new IllegalStateException("Stale Saga claim");
        var saga = guard.get();
        Timestamp now = saga.now();
        UUID id = UUID.randomUUID();
        Integer sequenceNo;
        Dispatch dispatch = null;
        if (send) {
            dispatch = findDispatch(stepId, saga).orElseThrow(() ->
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
            sequenceNo = jdbc.queryForObject("""
                    UPDATE saga_steps SET attempt_count=attempt_count+1,saga_generation=?,next_attempt_at=NULL,
                        updated_at=? WHERE step_id=? RETURNING attempt_count
                    """, Integer.class, generation, now, stepId);
        } else if ("QUERY".equals(kind)) {
            sequenceNo = jdbc.queryForObject("UPDATE saga_steps SET query_count=query_count+1,"
                    + "updated_at=? WHERE step_id=? AND status IN ('UNKNOWN','IN_PROGRESS') "
                    + "AND query_count<30 RETURNING query_count", Integer.class, now, stepId);
        } else if ("BACKGROUND_QUERY".equals(kind)) {
            sequenceNo = jdbc.queryForObject("UPDATE saga_steps SET background_query_count=background_query_count+1,"
                    + "updated_at=? WHERE step_id=? AND status='UNKNOWN' "
                    + "RETURNING background_query_count", Integer.class, now, stepId);
        } else {
            throw new IllegalArgumentException("Unsupported attempt kind: " + kind);
        }
        jdbc.update("INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at) VALUES (?,?,?,?,?)",
                id, stepId, kind, sequenceNo, now);
        if (dispatch != null) {
            jdbc.update("""
                    INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,action,new_state,correlation_id,happened_at)
                    SELECT gen_random_uuid(),st.saga_id,?,'WORKER','SEND_AUTHORIZED',
                        jsonb_build_object('intentId',?::text,'sendAttemptId',?::text,
                            'operation',st.operation,'generation',?::bigint,'sequenceNo',?::integer),
                        st.correlation_id,?
                    FROM saga_steps st WHERE st.step_id=?
                    """, dispatch.orderId(), dispatch.intentId(), id, generation, sequenceNo, now, stepId);
        }
        return id;
    }

    private record Dispatch(String orderId, UUID intentId, String operation, UUID attemptId, JsonNode payload) {}

    private Optional<Dispatch> findDispatch(UUID stepId, SagaPersistenceRepository.LockedSaga saga) {
        return jdbc.query("""
                SELECT s.order_id,i.intent_id,i.operation,i.payment_attempt_id,i.request_payload
                FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id JOIN sagas s ON st.saga_id=s.saga_id
                WHERE st.step_id=? AND st.saga_id=? AND i.saga_id=st.saga_id AND i.hash_schema_version='canonical-v1'
                  AND (i.status='AUTHORIZED' OR (i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation<=s.generation))
                  AND st.status IN ('NOT_STARTED','IN_PROGRESS') AND st.attempt_count<?
                  AND (st.next_attempt_at IS NULL OR st.next_attempt_at<=?)
                  AND (st.attempt_count=0 OR (st.failure_class='TRANSIENT' AND st.next_attempt_at IS NOT NULL))
                  AND NOT EXISTS (SELECT 1 FROM verified_evidence e WHERE e.intent_id=i.intent_id
                    AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                    AND e.evidence_hash IS NOT NULL AND e.status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED'))
                """, (rs, row) -> new Dispatch(rs.getString("order_id"), rs.getObject("intent_id", UUID.class),
                rs.getString("operation"), rs.getObject("payment_attempt_id", UUID.class),
                readPayload(rs.getString("request_payload"))), stepId, saga.id(), sendBudget, saga.now())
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

    public void finishAttempt(UUID attemptId, String outcome, String errorCode, String errorMessage) {
        jdbc.update("UPDATE saga_attempts SET finished_at=clock_timestamp(),outcome=?,error_code=?,error_message=? "
                + "WHERE attempt_id=? AND finished_at IS NULL", outcome, errorCode, errorMessage, attemptId);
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
                + "WHERE step_id=? AND status=? AND status NOT IN ('SUCCEEDED','FAILED')", target, resultPayload, ts(nextAttemptAt), ts(unknownSince),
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
