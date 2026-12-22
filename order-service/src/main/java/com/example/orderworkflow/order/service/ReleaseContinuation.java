package com.example.orderworkflow.order.service;

import com.example.orderworkflow.order.repository.ReleaseCompensationCaller;
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.ReleaseScope;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.InventoryEvidence;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.Outcome;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * One admitted RELEASE per caller-owned claim. No scanner or background activation.
 * Each invocation performs at most one of SEND, verified progress and terminal check.
 */
public final class ReleaseContinuation {
    private final JdbcTemplate db;
    private final ReleaseCompensationCaller caller;
    private final CompensationContinuationCoordinator continuation;

    public ReleaseContinuation(JdbcTemplate db, ReleaseCompensationCaller caller,
            CompensationContinuationCoordinator continuation) {
        this.db = db;
        this.caller = caller;
        this.continuation = continuation;
    }

    private record Hint(UUID proof, boolean closed, boolean dispatched) {}

    public Outcome advance(ReleaseScope scope, Claim claim) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || !scope.owner().token().equals(claim.token()) || scope.owner().generation() != claim.generation()) {
            return Outcome.REJECTED;
        }
        // Advisory only. Each command below reacquires the canonical locks and checks the DB clock.
        var hints = db.query("""
                SELECT e.evidence_id, b.status='CLOSED', i.dispatch_authorized_at IS NOT NULL
                FROM sagas s JOIN saga_intents i USING(saga_id)
                JOIN saga_steps st ON st.intent_id=i.intent_id AND st.saga_id=s.saga_id
                JOIN saga_obligations b ON b.saga_id=s.saga_id AND b.order_id=s.order_id
                  AND b.type='INVENTORY_RELEASE' AND b.related_entity_id=i.request_payload->>'reservationId'
                LEFT JOIN covered_order_evidence e ON e.order_id=s.order_id AND e.intent_id=i.intent_id
                  AND e.source_service='inventory-service' AND e.operation='RELEASE' AND e.status='RELEASED'
                  AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                  AND e.resource_id=b.related_entity_id AND e.entity_id=e.resource_id
                WHERE s.order_id=? AND s.saga_id=? AND s.branch=? AND s.claim_token=? AND s.generation=?
                  AND s.lease_until>clock_timestamp() AND s.status='COMPENSATING'
                  AND st.step_id=? AND i.intent_id=? AND i.operation='RELEASE' AND i.command_id=?
                  AND i.idempotency_key=? AND i.payload_hash=?
                  AND st.retry_in_flight IS NULL AND st.retry_waiter IS NULL
                  AND (b.status='OPEN' OR (b.status='CLOSED' AND NOT EXISTS (
                      SELECT FROM saga_obligations pending WHERE pending.saga_id=s.saga_id AND pending.status='OPEN')))
                LIMIT 2
                """, (rs, n) -> new Hint(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3)),
                scope.orderId(), scope.sagaId(), scope.branch().name(), claim.token(), claim.generation(),
                scope.stepId(), scope.intentId(), scope.commandId(), scope.key(), scope.hash());
        if (hints.size() != 1) return Outcome.REJECTED;
        var hint = hints.get(0);
        if (!hint.dispatched()) {
            if (hint.closed() || hint.proof() != null) return Outcome.REJECTED;
            caller.prepare(scope).ifPresent(caller::execute);
            return Outcome.WAITING;
        }
        if (hint.proof() == null) return Outcome.WAITING;
        if (!hint.closed()) {
            return continuation.tick(scope.orderId(), claim, scope.branch(),
                    Optional.of(new InventoryEvidence(hint.proof()))).outcome();
        }
        return continuation.tick(scope.orderId(), claim, scope.branch(), Optional.empty()).outcome();
    }
}
