package com.example.orderworkflow.order.repository;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Awaited;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Started;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@org.springframework.context.annotation.Profile("(integration | test) & !prod & !production")
@ConditionalOnProperty(name="order.refund.enabled", havingValue="true")
final class RefundCaller {
    record Candidate(UUID saga, String order, String branch, long generation, UUID step, UUID lateProof) {}
    record Work(Candidate candidate, Owner owner, Started started, String payment, String reason,
                String correlation, boolean terminal, Awaited waiting) {
        @Override public String toString() { return "RefundWork[redacted]"; }
    }
    private record Binding(UUID intent, UUID attempt, JsonNode payload, String correlation, UUID proof,
                           String outcome, boolean closed, boolean enrolled) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SagaPersistenceRepository persistence;
    private final DurableRetryRepository retries;
    private final OrderStateRepository orders;
    private final OrderStateMachine machine;
    private final ObjectMapper json;

    RefundCaller(JdbcTemplate jdbc, PlatformTransactionManager manager, SagaPersistenceRepository persistence,
            DurableRetryRepository retries, OrderStateRepository orders, OrderStateMachine machine, ObjectMapper json) {
        this.jdbc=jdbc;
        this.persistence=persistence;
        this.retries=retries;
        this.orders=orders;
        this.machine=machine;
        this.json=json;
        tx=new TransactionTemplate(manager);
        tx.setTimeout(5);
    }

    UUID fence() {
        return jdbc.queryForList("SELECT saga_id FROM sagas ORDER BY saga_id DESC LIMIT 1",UUID.class)
                .stream().findFirst().orElse(null);
    }

    List<Candidate> page(UUID after, UUID fence) {
        return jdbc.query("""
                SELECT s.saga_id,s.order_id,s.branch,s.generation,st.step_id,late.evidence_id FROM sagas s
                JOIN orders o USING(order_id) JOIN payment_obligations p USING(order_id)
                LEFT JOIN saga_steps st ON st.saga_id=s.saga_id AND st.operation='REFUND'
                LEFT JOIN verified_evidence late ON s.status='COMPLETED' AND o.status='EXPIRED'
                    AND s.branch='EXPIRY' AND late.order_id=s.order_id AND late.operation='CAPTURE'
                    AND late.payment_attempt_id=p.current_attempt_id AND late.source_service='payment-service'
                    AND late.status='SUCCEEDED' AND late.evidence_hash IS NOT NULL
                    AND p.successful_attempt_id IS NULL AND late.payload->>'debitEvidence'='POSTED'
                WHERE (?::uuid IS NULL OR s.saga_id>?) AND s.saga_id<=?
                  AND ((late.evidence_id IS NOT NULL AND st.step_id IS NULL) OR (s.status IN ('COMPENSATING','COMPENSATION_FAILED')
                  AND ((s.branch='EXPIRY' AND o.status='EXPIRING')
                    OR (s.branch='FAILURE' AND o.status IN ('COMPENSATING','COMPENSATION_FAILED'))
                    OR (s.branch='LATE_REFUND' AND o.status='EXPIRED'))
                  AND p.successful_attempt_id=p.current_attempt_id))
                  AND st.retry_reason IS DISTINCT FROM 'MANUAL_INTERVENTION'
                  AND (st.step_id IS NULL OR st.status NOT IN ('FAILED','SUCCEEDED')
                    OR NOT EXISTS (SELECT FROM saga_obligations b WHERE b.saga_id=s.saga_id AND b.status='OPEN'))
                ORDER BY s.saga_id LIMIT 32
                """, (r,n) -> new Candidate(r.getObject(1,UUID.class),r.getString(2),r.getString(3),
                        r.getLong(4),r.getObject(5,UUID.class),r.getObject(6,UUID.class)),after,after,fence);
    }

    private Binding binding(Candidate c) {
        var rows=jdbc.query("""
                SELECT i.intent_id,i.payment_attempt_id,i.request_payload,o.correlation_id,e.evidence_id,
                       e.status,b.status='CLOSED',st.retry_revision IS NOT NULL
                FROM saga_steps st JOIN saga_intents i USING(intent_id)
                JOIN sagas s ON s.saga_id=i.saga_id JOIN orders o USING(order_id)
                JOIN saga_obligations b ON b.saga_id=i.saga_id AND b.order_id=o.order_id
                    AND b.type='PAYMENT_REFUND' AND b.owner_service='payment-service'
                    AND b.related_entity_id=i.request_payload->>'paymentId'
                LEFT JOIN verified_evidence e ON e.intent_id=i.intent_id AND e.status IN ('SUCCEEDED','FAILED')
                WHERE st.step_id=? AND st.saga_id=? AND i.saga_id=st.saga_id AND i.operation='REFUND'
                  AND st.operation='REFUND' AND st.retry_reason IS DISTINCT FROM 'MANUAL_INTERVENTION'
                  AND (st.retry_branch IS NULL OR st.retry_branch=s.branch)
                  AND (st.retry_revision IS NOT NULL OR e.evidence_id IS NOT NULL
                    OR (st.attempt_count=0 AND st.status='NOT_STARTED' AND i.status='AUTHORIZED'
                        AND i.dispatch_authorized_at IS NULL AND st.next_attempt_at IS NULL
                        AND st.next_query_at IS NULL AND st.failure_class='NONE'))
                """,(r,n) -> {
                    try {
                        return new Binding(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                                json.readTree(r.getString(3)),r.getString(4),r.getObject(5,UUID.class),
                                r.getString(6),r.getBoolean(7),r.getBoolean(8));
                    } catch (java.io.IOException ex) { throw new IllegalStateException("Invalid Refund payload"); }
                },c.step(),c.saga());
        return rows.size()==1 ? rows.get(0) : null;
    }

    Work admit(Candidate c, Owner local, Awaited waiting) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Ambient TX");
        return tx.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout='1s'");
            if (c.lateProof()!=null) {
                // D-14 revalidates the terminal aggregate and current Capture proof under lock.
                orders.reopenForLateCapture(c.order(),c.lateProof());
                return null;
            }
            var saga=persistence.lock(c.order(),c.step()).filter(s -> s.id().equals(c.saga())
                    && s.claimable() && c.branch().equals(s.branch()) && s.claim().generation()==c.generation())
                    .orElse(null);
            if (saga==null) return null;
            Binding b=c.step()==null ? null : binding(c);
            if (c.step()==null) {
                if (!orders.refundReady(saga,c.order())) return null;
            } else if (b==null) return null;
            else if (b.closed()) {
                if (!"SUCCEEDED".equals(b.outcome()) || "LATE_REFUND".equals(saga.branch())
                        || !orders.refundTerminalReady(saga,c.order())) return null;
            } else if (b.proof()!=null) {
                if (!orders.refundFinal(saga,c.order(),c.step(),b.proof(),"FAILED".equals(b.outcome()))) return null;
            } else if (!"COMPENSATING".equals(saga.status()) || !orders.permitsDispatch(c.order(),saga,"REFUND",
                    b.intent(),b.attempt(),b.payload())) return null;

            Owner owner=local;
            if (owner==null || !saga.owns(owner.token(),owner.generation())) {
                var lease=Duration.ofSeconds(30);
                var claim=saga.claim().token()==null ? persistence.initialClaim(c.order(),lease)
                        : persistence.takeoverExpiredLease(c.order(),c.generation(),lease);
                if (claim.isEmpty()) return null;
                owner=new Owner(claim.get().token(),claim.get().generation());
            }
            saga=persistence.lock(c.order(),c.step()).orElseThrow();
            if (!saga.owns(owner.token(),owner.generation())) throw new IllegalStateException("Lost claim");
            var idle=new Work(c,owner,null,null,null,null,false,null);
            if (b==null) {
                orders.createRefund(saga,c.order());
                return idle;
            }
            if (b.closed()) return new Work(c,owner,null,null,null,null,true,null);
            if (b.proof()!=null) {
                boolean failed="FAILED".equals(b.outcome());
                // Legacy journaled SEND may consume verified proof, never enroll a fresh SEND.
                if (b.enrolled() && !retries.drainRefund(c.step(),owner,b.proof(),failed)) return idle;
                if (!orders.progressRefund(saga,c.order(),c.step(),b.proof(),failed))
                    throw new IllegalStateException("Refund evidence changed");
                if (!"LATE_REFUND".equals(c.branch()) || failed) {
                    jdbc.update("""
                            UPDATE saga_steps SET status=?,completed_at=?,updated_at=?,last_error=?,
                                failure_class='NONE' WHERE step_id=?
                            """,failed ? "FAILED" : "SUCCEEDED",saga.now(),saga.now(),
                            failed ? "REFUND_MANUAL" : null,c.step());
                }
                if (failed) org.slf4j.LoggerFactory.getLogger(RefundCaller.class)
                        .error("Refund requires manual intervention saga={}",c.saga());
                return idle;
            }
            if (!orders.permitsDispatch(c.order(),saga,"REFUND",b.intent(),b.attempt(),b.payload()))
                throw new IllegalStateException("Refund authority changed");
            var slot=retries.refundSlot(c.step(),owner,waiting);
            return new Work(c,owner,slot.started(),b.payload().path("paymentId").asText(),
                    b.payload().path("reason").asText(),b.correlation(),false,slot.waiting());
        });
    }

    void execute(Work work, RefundTransport transport) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Ambient TX");
        if (work.terminal()) {
            machine.finishCompensationContinuation(work.candidate().order(),work.owner().token(),
                    work.owner().generation(),ContinuationBranch.valueOf(work.candidate().branch()),Duration.ofSeconds(1));
        } else if (work.started()!=null) {
            transport.invoke(work);
            if (!Thread.currentThread().isInterrupted())
                retries.complete(work.candidate().step(),work.owner(),work.started().attemptId(),
                        Observation.UNKNOWN,null,"REFUND_RECONCILE");
        }
    }
}
