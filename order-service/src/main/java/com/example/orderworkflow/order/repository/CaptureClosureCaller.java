package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Started;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.LockedSaga;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name="order.closure.enabled", havingValue="true")
class CaptureClosureCaller {
    record Row(UUID id, String order, UUID saga, long generation, UUID intent, UUID original,
               String status, int sends, String snapshot, String lane) {
        boolean drain() { return "DRAIN".equals(lane); }
    }
    record Work(Row row, Owner owner, Started started) {}
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final RowMapper<Row> MAP = (r,n) -> new Row(r.getObject("step_id",UUID.class),
            r.getString("order_id"),r.getObject("saga_id",UUID.class),r.getLong("generation"),
            r.getObject("intent_id",UUID.class),r.getObject("o_intent_id",UUID.class),
            r.getString("status"),r.getInt("attempt_count"),r.getString("snapshot"),r.getString("lane"));

    private final JdbcTemplate jdbc;
    private final SagaPersistenceRepository persistence;
    private final ClosureRuntime runtime;
    private final DurableRetryRepository retries;
    private final ClosureHistory history;
    private final TransactionTemplate tx;
    private final String page;
    private final String exact;

    CaptureClosureCaller(JdbcTemplate jdbc, SagaPersistenceRepository persistence, ClosureRuntime runtime,
            DurableRetryRepository retries, ObjectMapper json, PlatformTransactionManager manager) throws IOException {
        this.jdbc=jdbc;
        this.persistence=persistence;
        this.runtime=runtime;
        this.retries=retries;
        this.history=new ClosureHistory(jdbc,json);
        tx=new TransactionTemplate(manager);
        tx.setTimeout(5);
        page=new ClassPathResource("capture-closure-page.sql").getContentAsString(StandardCharsets.UTF_8);
        exact="WITH page AS (SELECT * FROM saga_steps WHERE step_id=?)\n"+page.substring(page.indexOf("-- Shared discovery"));
    }

    UUID fence() {
        return jdbc.queryForList("SELECT step_id FROM saga_steps ORDER BY step_id DESC LIMIT 1",UUID.class)
                .stream().findFirst().orElse(null);
    }

    List<Row> page(UUID cursor, UUID fence) {
        return jdbc.query(page,MAP,cursor,cursor,fence);
    }

    Row read(UUID id) {
        return jdbc.query(exact,MAP,id).stream().findFirst().orElse(null);
    }

    private boolean eligible(LockedSaga saga, UUID original) {
        if (!"SUCCESS".equals(saga.branch()) || persistence.captureResolution(saga.id())
                != SagaPersistenceRepository.CaptureResolution.UNKNOWN) return false;
        return jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM saga_intents i JOIN saga_steps st USING(intent_id)
                JOIN sagas s ON s.saga_id=i.saga_id JOIN orders o ON o.order_id=s.order_id
                JOIN payment_obligations d ON d.order_id=o.order_id
                JOIN payment_attempts a ON a.obligation_id=d.obligation_id AND a.attempt_id=d.current_attempt_id
                JOIN LATERAL (SELECT * FROM saga_attempts WHERE step_id=st.step_id AND kind='SEND'
                              ORDER BY sequence_no DESC LIMIT 1) j ON true
                WHERE i.intent_id=? AND i.saga_id=? AND st.saga_id=i.saga_id
                  AND o.status='PENDING' AND o.expire_at<=? AND d.successful_attempt_id IS NULL
                  AND a.intent_id=i.intent_id AND a.attempt_id=i.payment_attempt_id
                  AND a.status IN ('NOT_STARTED','UNKNOWN') AND a.amount=o.total_amount AND a.currency=o.currency
                  AND i.operation='CAPTURE' AND st.operation=i.operation AND i.status='DISPATCH_AUTHORIZED'
                  AND st.command_id=i.command_id AND a.command_id=i.command_id AND st.request_payload=i.request_payload
                  AND st.idempotency_key=i.idempotency_key AND a.idempotency_key=i.idempotency_key
                  AND i.idempotency_key='payment:capture:'||d.obligation_id||':'||a.attempt_id||':v1'
                  AND st.payload_hash=i.payload_hash AND a.payload_hash=i.payload_hash
                  AND st.hash_schema_version=i.hash_schema_version AND a.hash_schema_version=i.hash_schema_version
                  AND i.hash_schema_version='canonical-v1' AND i.dispatch_generation<=s.generation
                  AND j.sequence_no=st.attempt_count AND j.started_at=i.dispatch_authorized_at
                  AND (j.slot_generation=i.dispatch_generation OR (j.slot_generation IS NULL AND EXISTS(
                      SELECT FROM saga_audit u WHERE u.saga_id=s.saga_id AND u.order_id=o.order_id
                      AND u.action='SEND_AUTHORIZED' AND u.happened_at=j.started_at
                      AND u.new_state @> jsonb_build_object('intentId',i.intent_id,'sendAttemptId',j.attempt_id,
                          'operation','CAPTURE','sequenceNo',j.sequence_no,'generation',i.dispatch_generation))))
                  AND NOT EXISTS(SELECT FROM verified_evidence v WHERE v.order_id=o.order_id
                      AND v.operation='CAPTURE' AND (v.status='SUCCEEDED' OR (v.intent_id=i.intent_id
                      AND v.status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED')))))
                """,Boolean.class,original,saga.id(),saga.now());
    }

    // Equality is the nullable compare part of the CAS. The canonical step lock stays held
    // across the comparison, claim and writes. A discovery row alone grants no rights.
    private LockedSaga validate(Row expected) {
        var saga=persistence.lock(expected.order(),expected.id()).orElse(null);
        if (saga==null || !saga.claimable() || !expected.equals(read(expected.id()))
                || !saga.id().equals(expected.saga()) || saga.claim().generation()!=expected.generation()) return null;
        if (expected.drain()) {
            if ("SUCCEEDED".equals(expected.status()) || "FAILED".equals(expected.status())) return null;
            var binding=history.load(expected.intent(),false,expected.sends()==0);
            if (!binding.original().intentId().equals(expected.original())) return null;
        } else if (!"ADMIT".equals(expected.lane()) || !eligible(saga,expected.intent())) return null;
        return saga;
    }

    Work admit(Row candidate, Owner local) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Ambient TX");
        return tx.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout='1000ms'");
            var saga=validate(candidate);
            if (saga==null) return null;
            Owner owner=local;
            if (local==null || !saga.owns(local.token(),local.generation())) {
                var claim=saga.claim().token()==null ? persistence.initialClaim(candidate.order(),LEASE)
                        : persistence.takeoverExpiredLease(candidate.order(),candidate.generation(),LEASE);
                if (claim.isEmpty()) return null;
                owner=new Owner(claim.get().token(),claim.get().generation());
            }
            var current=read(candidate.id());
            saga=validate(current);
            if (saga==null || !current.snapshot().equals(candidate.snapshot())
                    || !saga.owns(owner.token(),owner.generation())) throw new IllegalStateException("Stale claim");
            if (!current.drain()) {
                current=read(runtime.prepare(current.order(),current.intent(),owner));
                saga=validate(current);
                if (saga==null || !current.drain() || !candidate.intent().equals(current.original()))
                    throw new IllegalStateException("Invalid enrollment");
            }
            if (retries.drainCapture(current,saga,owner,null)) return new Work(current,owner,null);
            if (!eligible(saga,current.original())) return new Work(current,owner,null);
            UUID original=current.original();
            var started=retries.startCapture(current.id(),owner,locked -> eligible(locked,original)).orElse(null);
            return new Work(read(current.id()),owner,started);
        });
    }

    boolean complete(Work work) {
        return tx.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout='1000ms'");
            var saga=validate(work.row());
            return saga!=null && retries.drainCapture(work.row(),saga,work.owner(),work.started().attemptId());
        });
    }

    void send(Work work) {
        if (work.started()==null) return;
        var receipt=runtime.transmit(work.row().intent(),work.owner(),work.started());
        if (!work.started().attemptId().equals(receipt.attemptId())) throw ClosureHistory.invalid();
        if (!complete(work)) {
            org.slf4j.LoggerFactory.getLogger(CaptureClosureCaller.class)
                    .warn("Closure completion fenced step={}",work.row().id());
        }
    }
}
