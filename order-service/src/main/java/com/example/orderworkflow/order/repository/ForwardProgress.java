package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Advances a claimed Saga from Evidence already verified by Order. */
@Repository
public class ForwardProgress {
    private final SagaPersistenceRepository persistence;
    private final OrderStateRepository orders;
    private final OrderStateMachine state;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ForwardProgress(SagaPersistenceRepository persistence, OrderStateRepository orders,
            OrderStateMachine state, JdbcTemplate jdbc, ObjectMapper json) {
        this.persistence = persistence;
        this.orders = orders;
        this.state = state;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** evidenceId is the local verified_evidence primary key, independent of the owner's wire ID. */
    @Transactional
    public boolean advance(String orderId, UUID token, long generation, UUID evidenceId) {
        var locked = persistence.lock(orderId).filter(s -> s.claimable() && s.owns(token, generation)
                && "SUCCESS".equals(s.branch()));
        if (locked.isEmpty()) return false;
        var saga = locked.get();
        var proof = jdbc.query("""
                SELECT e.operation,e.status,e.resource_id,o.owner_principal_id,o.total_amount,o.currency,
                    o.reservation_id,o.expire_at
                FROM verified_evidence e JOIN saga_intents i ON i.intent_id=e.intent_id
                JOIN orders o ON o.order_id=e.order_id
                WHERE e.evidence_id=? AND e.order_id=? AND i.saga_id=?
                  AND e.operation=i.operation AND e.command_id=i.command_id
                  AND e.command_payload_hash=i.payload_hash AND e.evidence_hash IS NOT NULL
                  AND o.status='PENDING'
                  AND ((e.operation='CAPTURE' AND e.source_service='payment-service'
                        AND e.payment_attempt_id=i.payment_attempt_id)
                       OR (e.operation IN ('RESERVE','COMMIT') AND e.source_service='inventory-service'
                           AND i.request_payload->>'reservationId'=o.reservation_id
                           AND e.resource_id=o.reservation_id AND e.entity_id=o.reservation_id
                           AND (e.operation<>'COMMIT'
                                OR i.request_payload->>'commitId'=e.payload->>'commitId')))
                """, (rs, n) -> new Proof(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getBigDecimal(5).toPlainString(), rs.getString(6), rs.getString(7), rs.getTimestamp(8)),
                evidenceId, orderId, saga.id()).stream().findFirst();
        if (proof.isEmpty()) return false;
        var result = proof.get();
        if ("CAPTURE".equals(result.operation())) {
            if (!persistence.applyCaptureEvidence(orderId, token, generation, evidenceId)) return false;
            if ("FAILED".equals(result.status())) {
                return state.startCompensation(orderId, token, generation, "PAYMENT_FAILED")
                        == OrderStateMachine.Transition.APPLIED;
            }
            return "SUCCEEDED".equals(result.status()) && prepareCommit(orderId, saga, result.reservation());
        }
        if ("COMMIT".equals(result.operation()) && "COMMITTED".equals(result.status())) {
            return state.applyReservationEvidence(orderId, token, generation, evidenceId)
                    && state.confirm(orderId, token, generation) == OrderStateMachine.Transition.APPLIED;
        }
        if (!"RESERVE".equals(result.operation()) || !result.expiry().after(saga.now())) return false;
        if ("REJECTED".equals(result.status())) {
            return state.startCompensation(orderId, token, generation, "INVENTORY_REJECTED")
                    == OrderStateMachine.Transition.APPLIED;
        }
        if (!"RESERVED".equals(result.status()) || !result.reservation().equals(result.resource())) return false;
        var current = persistence.findCurrentAttempt(orderId);
        if (current.isEmpty() || current.get().attemptId() != null) return false;
        var obligation = current.get().obligationId();
        UUID attempt = UUID.randomUUID();
        var intent = PaymentAttemptAuthorization.captureIntent(json, orderId, obligation, attempt, result.owner(),
                result.amount(), result.currency());
        if (!persistence.insertCaptureAttempt(orderId, token, generation, obligation, null, attempt, intent)) return false;
        state.recordReservation(orderId, token, generation, "RESERVED", true, null);
        return true;
    }

    private boolean prepareCommit(String orderId, SagaPersistenceRepository.LockedSaga saga, String reservation) {
        UUID intentId = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "COMMIT").put("orderId", orderId)
                .put("reservationId", reservation).put("commitId", UUID.randomUUID().toString())
                .put("intentId", intentId.toString());
        String key = "inventory:commit:" + orderId + ":" + reservation + ":v1";
        if (!orders.permitsDispatch(orderId, saga, "COMMIT", intentId, null, payload)
                || Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM saga_intents WHERE saga_id=? AND idempotency_key=?)
                        """, Boolean.class, saga.id(), key))) return false;
        persistence.insertIntent(saga, new SagaPersistenceRepository.Intent(intentId, "COMMIT", UUID.randomUUID(),
                key, CanonicalJson.encode(payload), CanonicalJson.sha256(payload), "canonical-v1"));
        return true;
    }

    private record Proof(String operation, String status, String resource, String owner, String amount,
            String currency, String reservation, java.sql.Timestamp expiry) { }
}
