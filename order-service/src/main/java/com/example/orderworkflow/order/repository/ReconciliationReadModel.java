package com.example.orderworkflow.order.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Internal diagnostic projection only. Not a Spring bean or a route. A future adapter
 * must authenticate the operator before reading. No row here confers business authority.
 */
public final class ReconciliationReadModel {
    private static final int PAGE_SIZE = 20;
    private static final List<String> HISTORIES = List.of("paymentAttempts", "steps", "obligations", "evidence", "audit");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public ReconciliationReadModel(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // One MVCC snapshot. Aggregate each history independently to avoid multiplying
    // evidence by obligations. Never select payloads, claim handles or raw errors.
    public Optional<JsonNode> find(String orderId) {
        return find(orderId, 0);
    }

    /** Zero-based pages. Each call observes a new snapshot; summaries cover the whole order.
     * Restart at page zero after concurrent changes. Not a cursor for dispatch or decisions. */
    public Optional<JsonNode> find(String orderId, int page) {
        if (page < 0) throw new IllegalArgumentException("Negative history page");
        return jdbc.query("""
                WITH bounds AS (SELECT ?::int AS lookahead, ?::bigint AS skip_rows)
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
                      FROM (SELECT a.* FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                      WHERE p.order_id=o.order_id
                            ORDER BY a.ordinal,a.attempt_id LIMIT (SELECT lookahead FROM bounds)
                            OFFSET (SELECT skip_rows FROM bounds)) a),'[]'),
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
                  'hasVerifiedRefundFailure',EXISTS (SELECT FROM verified_evidence e WHERE e.order_id=o.order_id
                      AND e.operation='REFUND' AND e.source_service='payment-service' AND e.status='FAILED'),
                  'steps',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'stepId',t.step_id,'intentId',t.intent_id,'operation',t.operation,'status',t.status,
                      'sendCount',t.attempt_count,'queryCount',t.query_count,'backgroundQueries',t.background_query_count,
                      'fastQueries',t.fast_query_count,'slowQueries',t.slow_query_count,
                      'paymentLookups',t.payment_lookup_count,'unknownSince',t.unknown_since,
                      'nextAttemptAt',t.next_attempt_at,'nextQueryAt',t.next_query_at,'policyVersion',t.policy_version,
                      'phase',t.retry_phase,'reason',t.retry_reason) ORDER BY t.step_id)
                      FROM (SELECT t.* FROM saga_steps t WHERE t.saga_id=s.saga_id
                            ORDER BY t.step_id LIMIT (SELECT lookahead FROM bounds)
                            OFFSET (SELECT skip_rows FROM bounds)) t),'[]'),
                  'obligations',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'obligationId',b.obligation_id,'type',b.type,'status',b.status,
                      'relatedEntityId',b.related_entity_id) ORDER BY b.obligation_id)
                      FROM (SELECT b.* FROM saga_obligations b WHERE b.saga_id=s.saga_id AND b.order_id=o.order_id
                            ORDER BY b.obligation_id LIMIT (SELECT lookahead FROM bounds)
                            OFFSET (SELECT skip_rows FROM bounds)) b),'[]'),
                  'evidence',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'evidenceId',e.evidence_id,'source',e.source_service,'operation',e.operation,
                      'version',e.evidence_version,'intentId',e.intent_id,'status',e.status,
                      'attemptId',e.payment_attempt_id,'verifiedAt',e.verified_at) ORDER BY e.verified_at,e.evidence_id)
                      FROM (SELECT e.* FROM verified_evidence e WHERE e.order_id=o.order_id
                            ORDER BY e.verified_at,e.evidence_id LIMIT (SELECT lookahead FROM bounds)
                            OFFSET (SELECT skip_rows FROM bounds)) e),'[]'),
                  'audit',COALESCE((SELECT jsonb_agg(jsonb_build_object(
                      'auditId',a.audit_id,'actorType',a.actor_type,'action',a.action,'reason',a.reason_code,
                      'evidenceIds',a.evidence_ids[1:20],
                      'evidenceIdsTruncated',cardinality(a.evidence_ids)>20,'at',a.happened_at) ORDER BY a.happened_at,a.audit_id)
                      FROM (SELECT a.* FROM saga_audit a WHERE a.saga_id=s.saga_id AND a.order_id=o.order_id
                            ORDER BY a.happened_at,a.audit_id LIMIT (SELECT lookahead FROM bounds)
                            OFFSET (SELECT skip_rows FROM bounds)) a),'[]')
                ) FROM orders o JOIN sagas s USING(order_id) WHERE o.order_id=?
                """, (rs, row) -> {
                    try {
                        ObjectNode result = (ObjectNode) json.readTree(rs.getString(1));
                        result.put("page", page);
                        result.put("pageSize", PAGE_SIZE);
                        ObjectNode more = result.putObject("hasMore");
                        for (String name : HISTORIES) {
                            ArrayNode rows = (ArrayNode) result.required(name);
                            more.put(name, rows.size() > PAGE_SIZE);
                            if (rows.size() > PAGE_SIZE) rows.remove(PAGE_SIZE);
                        }
                        return (JsonNode) result;
                    } catch (IOException invalid) {
                        throw new SQLException("Invalid reconciliation projection");
                    }
                }, PAGE_SIZE + 1, (long) page * PAGE_SIZE, orderId).stream().findFirst();
    }
}
