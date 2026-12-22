package com.example.orderworkflow.order.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Internal diagnostic projection only. Not a Spring bean or a route. A future adapter
 * must authenticate the operator before reading. No row here confers business authority.
 */
public final class ReconciliationReadModel {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ReconciliationReadModel(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // One MVCC snapshot. Aggregate each history independently to avoid multiplying
    // evidence by obligations. Never select payloads, claim handles or raw errors.
    public Optional<JsonNode> find(String orderId) {
        return jdbc.query("""
                SELECT jsonb_build_object(
                  'orderId',o.order_id,'status',o.status,'expireAt',o.expire_at,
                  'reservationId',o.reservation_id,'reservationStatus',o.reservation_status,
                  'paymentId',o.payment_id,'captureStatus',o.capture_status,
                  'refundId',o.refund_id,'refundStatus',o.refund_status,
                  'paymentObligation',(SELECT jsonb_build_object('obligationId',p.obligation_id,
                      'status',p.status,'currentAttemptId',p.current_attempt_id,
                      'successfulAttemptId',p.successful_attempt_id)
                      FROM payment_obligations p WHERE p.order_id=o.order_id),
                  'paymentAttempts',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'attemptId',a.attempt_id,'ordinal',a.ordinal,'status',a.status,
                      'debitEvidence',a.debit_evidence) ORDER BY a.ordinal,a.attempt_id)
                      FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                      WHERE p.order_id=o.order_id),'[]'),
                  'saga',jsonb_build_object('sagaId',s.saga_id,'branch',s.branch,'status',s.status,
                      'generation',s.generation,'operation',s.current_operation),
                  'manualInterventionRequired',s.manual_intervention_required,
                  'unresolved',o.unknown_operation IS NOT NULL OR o.capture_status IN ('UNKNOWN','IN_PROGRESS')
                      OR o.refund_status IN ('UNKNOWN','IN_PROGRESS')
                      OR EXISTS (SELECT FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                          WHERE p.order_id=o.order_id AND p.current_attempt_id=a.attempt_id
                            AND a.status IN ('UNKNOWN','IN_PROGRESS'))
                      OR s.status IN ('RECONCILING','RECONCILIATION_REQUIRED','COMPENSATION_FAILED')
                      OR EXISTS (SELECT FROM saga_steps t WHERE t.saga_id=s.saga_id AND
                          (t.status IN ('UNKNOWN','IN_PROGRESS') OR t.retry_reason='MANUAL_INTERVENTION')),
                  'failedRefund',EXISTS (SELECT FROM verified_evidence e WHERE e.order_id=o.order_id
                      AND e.operation='REFUND' AND e.source_service='payment-service' AND e.status='FAILED'),
                  'steps',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'stepId',t.step_id,'intentId',t.intent_id,'operation',t.operation,'status',t.status,
                      'sendCount',t.attempt_count,'queryCount',t.query_count,'backgroundQueries',t.background_query_count,
                      'fastQueries',t.fast_query_count,'slowQueries',t.slow_query_count,
                      'paymentLookups',t.payment_lookup_count,'unknownSince',t.unknown_since,
                      'nextAttemptAt',t.next_attempt_at,'nextQueryAt',t.next_query_at,'policyVersion',t.policy_version,
                      'phase',t.retry_phase,'reason',t.retry_reason) ORDER BY t.step_id)
                      FROM saga_steps t WHERE t.saga_id=s.saga_id),'[]'),
                  'obligations',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'obligationId',b.obligation_id,'type',b.type,'status',b.status,
                      'relatedEntityId',b.related_entity_id) ORDER BY b.obligation_id)
                      FROM saga_obligations b WHERE b.saga_id=s.saga_id AND b.order_id=o.order_id),'[]'),
                  'evidence',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'evidenceId',e.evidence_id,'source',e.source_service,'operation',e.operation,
                      'version',e.evidence_version,'intentId',e.intent_id,'status',e.status,
                      'attemptId',e.payment_attempt_id,'verifiedAt',e.verified_at) ORDER BY e.verified_at,e.evidence_id)
                      FROM verified_evidence e WHERE e.order_id=o.order_id),'[]'),
                  'audit',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'auditId',a.audit_id,'actorType',a.actor_type,'action',a.action,'reason',a.reason_code,
                      'evidenceIds',a.evidence_ids,'at',a.happened_at) ORDER BY a.happened_at,a.audit_id)
                      FROM saga_audit a WHERE a.saga_id=s.saga_id AND a.order_id=o.order_id),'[]')
                ) FROM orders o JOIN sagas s USING(order_id) WHERE o.order_id=?
                """, (rs, row) -> {
                    try {
                        return json.readTree(rs.getString(1));
                    } catch (IOException invalid) {
                        throw new SQLException("Invalid reconciliation projection");
                    }
                }, orderId).stream().findFirst();
    }
}
