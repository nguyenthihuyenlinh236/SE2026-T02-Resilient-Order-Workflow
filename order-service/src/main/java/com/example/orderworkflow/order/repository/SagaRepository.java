package com.example.orderworkflow.order.repository;

import java.sql.Timestamp;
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

    public SagaRepository(JdbcTemplate jdbc, SagaPersistenceRepository persistence) {
        this.jdbc = jdbc;
        this.persistence = persistence;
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
                  AND i.status='DISPATCH_AUTHORIZED' AND i.issued_generation=s.generation
                  AND s.lease_until>clock_timestamp() AND s.status<>'COMPLETED'
                  AND (i.operation NOT IN ('RESERVE','CAPTURE','COMMIT') OR s.forward_dispatch_open)
                ORDER BY st.next_attempt_at NULLS FIRST,st.created_at LIMIT ?
                """, (rs, n) -> step(rs), limit);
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

    @Transactional
    public UUID insertAttempt(UUID stepId, String kind, UUID token, long generation) {
        var guard = lockStepOwner(stepId, token, generation);
        if (guard.isEmpty()) throw new IllegalStateException("Stale Saga claim");
        Timestamp now = guard.get().now();
        if ("SEND".equals(kind) && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM saga_steps st JOIN saga_intents i ON i.intent_id=st.intent_id
                    JOIN sagas s ON s.saga_id=st.saga_id JOIN orders o ON o.order_id=s.order_id
                    WHERE st.step_id=? AND i.status='DISPATCH_AUTHORIZED' AND i.issued_generation=?
                    AND ((i.operation IN ('RESERVE','CAPTURE','COMMIT') AND s.forward_dispatch_open
                          AND s.branch='SUCCESS' AND o.status='PENDING' AND o.expire_at>?)
                         OR (i.operation IN ('RELEASE','CANCEL','UNDO_COMMIT','REFUND')
                             AND (s.branch IN ('FAILURE','EXPIRY')
                                  OR s.branch='LATE_REFUND' AND i.operation='REFUND')
                             AND o.capture_status NOT IN ('UNKNOWN','IN_PROGRESS')
                             AND NOT EXISTS (SELECT 1 FROM payment_obligations p JOIN payment_attempts a
                                ON a.obligation_id=p.obligation_id AND a.attempt_id=p.current_attempt_id
                                WHERE p.order_id=o.order_id AND a.status IN ('UNKNOWN','IN_PROGRESS')))
                         OR (i.operation='CLOSURE' AND s.branch IN ('SUCCESS','FAILURE','EXPIRY'))))
                """, Boolean.class, stepId, generation, now))) {
            throw new IllegalStateException("Intent has no current dispatch right");
        }
        UUID id = UUID.randomUUID();
        Integer sequenceNo;
        if ("SEND".equals(kind)) {
            sequenceNo = jdbc.queryForObject("UPDATE saga_steps SET attempt_count=attempt_count+1,"
                    + "updated_at=? WHERE step_id=? AND status NOT IN ('SUCCEEDED','FAILED') "
                    + "RETURNING attempt_count", Integer.class, now, stepId);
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
        return id;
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
