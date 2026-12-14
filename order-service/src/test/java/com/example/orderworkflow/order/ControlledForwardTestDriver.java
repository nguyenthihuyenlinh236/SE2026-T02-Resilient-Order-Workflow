package com.example.orderworkflow.order;

import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.orchestration.ForwardRunner.Outcome;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaRepository.ForwardClaim;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** An explicitly invoked test fixture; the local handle confers no dispatch rights. */
final class ControlledForwardTestDriver {
    enum Slot {
        EMPTY, CLAIMED, BUSY, ACTIONABLE, WAITING_EVIDENCE, UNRESOLVED, NO_ACTION,
        READ_FAILED, TERMINAL, DISPLACED, STALE, LEASE_EXPIRED, TTL_EXPIRED
    }

    record Tick(Slot slot, Outcome action) { }

    private static final Set<Slot> RELEASE = Set.of(
            Slot.TERMINAL, Slot.DISPLACED, Slot.STALE, Slot.LEASE_EXPIRED, Slot.TTL_EXPIRED);
    private final ForwardRunner runner;
    private final SagaRepository sagas;
    private final JdbcTemplate jdbc;
    private final Duration lease;
    private final TransactionTemplate snapshot;
    private final Semaphore lane = new Semaphore(1);
    private volatile ForwardClaim held;

    ControlledForwardTestDriver(ForwardRunner runner, SagaRepository sagas, JdbcTemplate jdbc,
            PlatformTransactionManager transactions, Duration lease) {
        this.runner = runner;
        this.sagas = sagas;
        this.jdbc = jdbc;
        this.lease = lease;
        snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    ForwardClaim held() {
        return held;
    }

    Tick tick() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Test driver requires no enclosing transaction");
        }
        if (!lane.tryAcquire()) return new Tick(Slot.BUSY, null);
        try {
            if (held == null) {
                held = runner.claimNext(lease).orElse(null);
                return new Tick(held == null ? Slot.EMPTY : Slot.CLAIMED, null);
            }
            Slot before = classify(held);
            if (before != Slot.ACTIONABLE) return finish(before, null);

            Outcome action = runner.runOnce(held);
            return finish(classify(held), action);
        } finally {
            lane.release();
        }
    }

    private Tick finish(Slot slot, Outcome action) {
        if (RELEASE.contains(slot)) held = null;
        return new Tick(slot, action);
    }

    private Slot classify(ForwardClaim handle) {
        try {
            return snapshot.execute(status -> readSlot(handle));
        } catch (DataAccessException | TransactionException failed) {
            return Slot.READ_FAILED;
        }
    }

    private Slot readSlot(ForwardClaim handle) {
        var rows = jdbc.query("""
                SELECT o.status,s.status,s.branch,s.forward_dispatch_open,s.claim_token,s.generation,
                    s.lease_until,o.expire_at,clock_timestamp()
                FROM orders o LEFT JOIN sagas s USING(order_id) WHERE o.order_id=?
                """, (rs, n) -> new ClaimRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4),
                        rs.getObject(5, UUID.class), rs.getLong(6), rs.getTimestamp(7), rs.getTimestamp(8),
                        rs.getTimestamp(9)), handle.orderId());
        if (rows.isEmpty()) return Slot.NO_ACTION;
        var row = rows.get(0);
        if (Set.of("CONFIRMED", "FAILED", "EXPIRED").contains(row.orderStatus())
                || "COMPLETED".equals(row.sagaStatus())) return Slot.TERMINAL;
        if (row.sagaStatus() == null) return Slot.NO_ACTION;
        if (!"PENDING".equals(row.orderStatus()) || !"SUCCESS".equals(row.branch()) || !row.forwardOpen()) {
            return Slot.DISPLACED;
        }
        var claim = handle.claim();
        if (!claim.token().equals(row.token()) || claim.generation() != row.generation()) return Slot.STALE;
        if (row.leaseUntil() == null || !row.now().before(row.leaseUntil())) return Slot.LEASE_EXPIRED;
        if (!row.now().before(row.expireAt())) return Slot.TTL_EXPIRED;

        // Reuse B4's proof/first-SEND selection in the same snapshot, for observation only.
        if (sagas.findForwardWork(handle.orderId(), claim).isPresent()) return Slot.ACTIONABLE;
        return readWaitingStage(handle.orderId());
    }

    private Slot readWaitingStage(String orderId) {
        // Observe transport for the current stage only; a previous stage's SEND is historical.
        return jdbc.query("""
                SELECT st.status, i.dispatch_generation IS NOT NULL AS sent, last_send.outcome,
                    EXISTS (SELECT 1 FROM verified_evidence e
                        WHERE e.intent_id=i.intent_id AND e.command_id=i.command_id AND e.order_id=s.order_id
                          AND e.operation='CAPTURE' AND e.source_service='payment-service'
                          AND e.payment_attempt_id=i.payment_attempt_id AND e.command_payload_hash=i.payload_hash
                          AND e.evidence_hash IS NOT NULL AND e.status IN ('UNKNOWN','IN_PROGRESS')) AS unresolved
                FROM sagas s JOIN saga_intents i USING(saga_id)
                JOIN saga_steps st ON st.intent_id=i.intent_id AND st.saga_id=s.saga_id
                LEFT JOIN LATERAL (
                    SELECT outcome FROM saga_attempts a WHERE a.step_id=st.step_id AND a.kind='SEND'
                    ORDER BY a.sequence_no DESC LIMIT 1
                ) last_send ON true
                WHERE s.order_id=? AND (i.operation IN ('RESERVE','COMMIT') OR
                    (i.operation='CAPTURE' AND EXISTS (SELECT 1 FROM payment_obligations p
                     WHERE p.order_id=s.order_id AND p.current_attempt_id=i.payment_attempt_id)))
                ORDER BY CASE i.operation WHEN 'COMMIT' THEN 2 WHEN 'CAPTURE' THEN 1 ELSE 0 END DESC,
                    i.created_at DESC,i.intent_id LIMIT 1
                """, (rs, n) -> {
                    String state = rs.getString(1);
                    if (rs.getBoolean(4) || "UNKNOWN".equals(state) || "IN_PROGRESS".equals(state)) return Slot.UNRESOLVED;
                    if (!rs.getBoolean(2)) return Slot.NO_ACTION;
                    return "OBSERVED".equals(rs.getString(3)) ? Slot.WAITING_EVIDENCE : Slot.UNRESOLVED;
                }, orderId).stream().findFirst().orElse(Slot.NO_ACTION);
    }

    private record ClaimRow(String orderStatus, String sagaStatus, String branch, boolean forwardOpen,
            UUID token, long generation, Timestamp leaseUntil, Timestamp expireAt, Timestamp now) { }
}
