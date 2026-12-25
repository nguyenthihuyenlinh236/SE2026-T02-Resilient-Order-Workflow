package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.service.OrderException;
import com.example.orderworkflow.order.service.RefundEvidenceProgress;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class RefundEvidenceProgressIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String HASH = "a".repeat(64);
    private static final BigDecimal TOTAL = new BigDecimal("100.00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OrderStateMachine machine;
    @Autowired CompensationIntentCoordinator coordinator;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired RefundEvidenceProgress progress;
    @Autowired OrderEvidenceIntake intake;

    private static final String PAYMENT = "payment-service";
    private final String order = "ord-" + UUID.randomUUID();
    private final String payment = "pay-" + order;
    private final String refund = "ref-" + order;
    private final UUID attempt = UUID.randomUUID();
    private UUID token;
    private long generation;
    private Intent intent;

    // API14 §13.4. The owner snapshot is constructed independently of the submitted envelope.
    private UUID accept(Intent command, String resource, String status, int version, String fault) throws Exception {
        boolean capture = command.operation().equals("CAPTURE");
        String wireId = UUID.randomUUID().toString();
        String reason = "FAILED".equals(status) ? "DECLINED" : null;
        var facts = new OrderEvidenceIntake.Facts(PAYMENT, order, command.id(), command.operation(),
                command.commandId(), attempt, resource, status, reason, TOTAL, "VND",
                BigInteger.valueOf(version), command.hash());
        var result = json.createObjectNode().put("paymentId", payment);
        if (capture) result.put("debitEvidence", "POSTED").put("retryable", false);
        else result.put("refundId", refund);
        var body = json.createObjectNode().put("sourceService", PAYMENT).put("operation", command.operation())
                .put("orderId", order).put("commandId", command.commandId().toString())
                .put("intentId", command.id().toString()).put("attemptId", attempt.toString())
                .put("resourceId", resource).put("resourceVersion", version).put("evidenceId", wireId)
                .put("observedAt", "2026-12-05T06:00:00Z").put("commandPayloadHash", command.hash())
                .put("amount", "100.00").put("currency", "VND").put("reasonCode", reason).put("status", status);
        if ("journal".equals(fault)) result.put("paymentId", "other");
        if ("wire".equals(fault)) body.put("amount", "99.00");
        body.put("evidenceHash", CanonicalJson.sha256(body));
        var receipt = intake.intake(PAYMENT, "evidence:" + PAYMENT + ":" + command.operation() + ":" + wireId + ":v1",
                json.writeValueAsBytes(body), ignored -> Optional.of(new OrderEvidenceIntake.JournalSnapshot(
                        facts, command.key(), result, null, null)));
        assertThat(receipt.disposition()).isEqualTo(OrderEvidenceIntake.Disposition.ACCEPTED);
        return jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE order_id=? "
                + "AND payload->'_envelope'->>'evidenceId'=?", UUID.class, order, wireId);
    }

    private void prepare(boolean namedResource, boolean failure) throws Exception {
        jdbc.update("INSERT INTO users(principal_id,username,password_hash,status) VALUES (?,?,?,'ACTIVE')",
                order, order, "unused-fixture-hash");
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                    reservation_id,correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,
                    clock_timestamp()-interval '15 minutes',clock_timestamp(),clock_timestamp(),
                    ?,'VERIFIED','MOCK_ACCOUNT',clock_timestamp(),'consent')
                """, order, "res-" + order, order, order);
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch) VALUES (gen_random_uuid(),?,'RUNNING','SUCCESS')", order);
        token = machine.claimExpired(order);
        generation = jdbc.queryForObject("SELECT generation FROM sagas WHERE order_id=?", Long.class, order);
        if (failure) {
            jdbc.update("UPDATE orders SET status='COMPENSATING',failure_reason_code='INVENTORY_REJECTED' WHERE order_id=?", order);
            jdbc.update("UPDATE sagas SET branch='FAILURE' WHERE order_id=?", order);
        }
        var capture = new Intent(UUID.randomUUID(), "CAPTURE", UUID.randomUUID(), "fixture:" + order,
                "{}", HASH, "canonical-v1");
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,
                    request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation,status,
                    dispatch_authorized_at,dispatch_generation)
                SELECT ?,saga_id,'CAPTURE',?,?,'{}','{}',?,'canonical-v1',generation,'DISPATCH_AUTHORIZED',
                    clock_timestamp(),generation FROM sagas WHERE order_id=?
                """, capture.id(), capture.commandId(), capture.key(), HASH, order);
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency,payment_id,status,debit_evidence,final_at)
                SELECT ?,obligation_id,1,?,?,?,?,'canonical-v1',100.00,'VND',?,'SUCCEEDED','POSTED',clock_timestamp()
                FROM payment_obligations WHERE order_id=?
                """, attempt, capture.commandId(), capture.id(), capture.key(), HASH, payment, order);
        jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, capture.id());
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=?,successful_attempt_id=? WHERE order_id=?",
                attempt, attempt, order);
        accept(capture, namedResource ? payment : null, "SUCCEEDED", 1, "");
        intent = coordinator.materialize(order, token, generation).createdIntent();
        assertThat(intent.operation()).isEqualTo("REFUND");
        // Pre-existing dispatch fixture. Progress itself must never authorize a SEND.
        jdbc.update("""
                UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_generation=issued_generation,
                    dispatch_authorized_at=clock_timestamp() WHERE intent_id=?
                """, intent.id());
        jdbc.update("UPDATE saga_steps SET attempt_count=1 WHERE intent_id=?", intent.id());
        jdbc.update("""
                INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at)
                SELECT gen_random_uuid(),step_id,'SEND',1,i.dispatch_authorized_at
                FROM saga_steps st JOIN saga_intents i USING(intent_id) WHERE i.intent_id=?
                """, intent.id());
    }

    private boolean advance(UUID proof) {
        return progress.advance(order, token, generation, proof);
    }

    private Map<String, Object> state() {
        return jdbc.queryForMap("""
                SELECT o.status,o.version,o.refund_status,o.refund_verified,o.refund_id,b.status AS obligation,
                       b.closed_at,o.updated_at,o.xmin::text AS order_tx,b.xmin::text AS obligation_tx
                FROM orders o JOIN saga_obligations b USING(order_id) WHERE o.order_id=? AND b.type='PAYMENT_REFUND'
                    AND b.related_entity_id=?
                """, order, payment);
    }

    private List<String> effects() {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM payment_attempts t
                UNION ALL SELECT to_jsonb(t)::text FROM payment_obligations t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_intents t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_steps t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_attempts t
                UNION ALL SELECT to_jsonb(t)::text FROM sagas t
                UNION ALL SELECT to_jsonb(t)::text FROM verified_evidence t
                UNION ALL SELECT to_jsonb(t)::text FROM outbox_events t
                UNION ALL SELECT to_jsonb(t)::text FROM gate_invocations t
                UNION ALL SELECT (to_jsonb(t)-ARRAY['version','refund_id','refund_status','refund_verified','updated_at'])::text
                    FROM orders t ORDER BY 1
                """, String.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentSuccessAndReplayOnlyChangeProjectionAndObligation(boolean failure) throws Exception {
        prepare(failure, failure);
        var proof = accept(intent, payment, "SUCCEEDED", 1, "");
        var before = state();
        assertThat(before).containsEntry("obligation", "OPEN").containsEntry("refund_verified", false);
        var effects = effects();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> call = () -> {
                ready.countDown();
                start.await();
                return advance(proof);
            };
            var first = pool.submit(call);
            var second = pool.submit(call);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        var after = state();
        assertThat(after).containsEntry("status", failure ? "COMPENSATING" : "EXPIRING")
                .containsEntry("version", (Long) before.get("version") + 1)
                .containsEntry("refund_verified", true).containsEntry("refund_id", refund)
                .containsEntry("refund_status", "SUCCEEDED").containsEntry("obligation", "CLOSED")
                .containsEntry("order_tx", after.get("obligation_tx"));
        assertThat(advance(proof)).isTrue();
        assertThat(state()).isEqualTo(after);
        assertThat(effects()).isEqualTo(effects);

        jdbc.update("UPDATE orders SET refund_id='conflict' WHERE order_id=?", order);
        var conflicting = state();
        assertThat(advance(proof)).isFalse();
        assertThat(state()).isEqualTo(conflicting);
    }

    @ParameterizedTest
    @ValueSource(strings = {"IN_PROGRESS", "UNKNOWN", "FAILED"})
    void unresolvedAndManualOutcomesCannotCloseOrReplace(String status) throws Exception {
        prepare(false, false);
        var proof = accept(intent, payment, status, 1, "");
        var before = state();
        var effects = effects();
        assertThat(advance(proof)).isFalse();
        var decision = coordinator.materialize(order, token, generation);
        assertThat(decision.createdIntent()).isNull();
        assertThat(state()).isEqualTo(before);
        assertThat(effects()).isEqualTo(effects);
        if ("FAILED".equals(status)) {
            assertThat(decision.decision().reason()).isEqualTo("REFUND_MANUAL");
            assertThatThrownBy(() -> accept(intent, payment, "SUCCEEDED", 2, "")).isInstanceOf(OrderException.class);
        } else {
            jdbc.update("UPDATE orders SET refund_status=?,refund_id=? WHERE order_id=?", status, refund, order);
            assertThat(advance(accept(intent, payment, "SUCCEEDED", 2, ""))).isTrue();
        }
    }

    @Test
    void intakeRejectsMismatchedCaptureAndOwnerProof() throws Exception {
        prepare(true, false);
        var before = state();
        for (String fault : List.of("wire", "journal")) {
            assertThatThrownBy(() -> accept(intent, payment, "SUCCEEDED", 1, fault)).isInstanceOf(OrderException.class);
        }
        jdbc.update("UPDATE verified_evidence SET resource_id='different' WHERE order_id=? AND operation='CAPTURE'", order);
        assertThatThrownBy(() -> accept(intent, payment, "SUCCEEDED", 1, "")).isInstanceOf(OrderException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=? AND operation='REFUND'",
                Integer.class, order)).isZero();
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void rejectsAmbientTransactionStaleTokenGenerationAndExpiredLease() throws Exception {
        prepare(false, false);
        var proof = accept(intent, payment, "SUCCEEDED", 1, "");
        var before = state();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(tx -> advance(proof)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ambient");
        assertThat(progress.advance(order, UUID.randomUUID(), generation, proof)).isFalse();
        assertThat(progress.advance(order, token, generation - 1, proof)).isFalse();
        assertThat(advance(UUID.randomUUID())).isFalse();
        jdbc.update("UPDATE sagas SET lease_until=clock_timestamp() WHERE order_id=?", order);
        assertThat(advance(proof)).isFalse();
        assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"attempt", "payment", "refund", "amount", "currency", "hash", "command", "owner",
            "capture", "step", "dispatch", "projection", "partial", "closed", "ambiguous", "conflict", "recovery", "branch",
            "canonical", "obligation", "failedProjection"})
    void revalidatesPersistedBindingsUnderLock(String fault) throws Exception {
        prepare(false, false);
        var proof = accept(intent, payment, "SUCCEEDED", 1, "");
        switch (fault) {
            case "canonical" -> {
                for (String table : List.of("saga_intents", "saga_steps")) {
                    jdbc.update("UPDATE " + table + " SET payload_hash=? WHERE intent_id=?", HASH, intent.id());
                }
                jdbc.update("UPDATE verified_evidence SET command_payload_hash=? WHERE evidence_id=?", HASH, proof);
            }
            case "obligation" -> jdbc.update("UPDATE saga_obligations SET owner_service='inventory-service' WHERE order_id=?", order);
            case "failedProjection" -> jdbc.update("UPDATE orders SET refund_status='FAILED',refund_verified=true WHERE order_id=?", order);
            case "attempt" -> jdbc.update("UPDATE verified_evidence SET payment_attempt_id=NULL WHERE evidence_id=?", proof);
            case "payment" -> jdbc.update("UPDATE verified_evidence SET resource_id='wrong' WHERE evidence_id=?", proof);
            case "refund" -> jdbc.update("UPDATE verified_evidence SET entity_id='wrong' WHERE evidence_id=?", proof);
            case "amount" -> jdbc.update("UPDATE verified_evidence SET amount=99 WHERE evidence_id=?", proof);
            case "currency" -> jdbc.update("UPDATE verified_evidence SET currency='USD' WHERE evidence_id=?", proof);
            case "hash" -> jdbc.update("UPDATE verified_evidence SET command_payload_hash=? WHERE evidence_id=?", HASH, proof);
            case "command" -> jdbc.update("UPDATE verified_evidence SET command_id=gen_random_uuid() WHERE evidence_id=?", proof);
            case "owner" -> jdbc.update("UPDATE payment_obligations SET owner_principal_id=NULL WHERE order_id=?", order);
            case "capture" -> jdbc.update("UPDATE verified_evidence SET resource_id='other' WHERE operation='CAPTURE' AND order_id=?", order);
            case "step" -> jdbc.update("UPDATE saga_steps SET payload_hash=? WHERE intent_id=?", HASH, intent.id());
            case "dispatch" -> jdbc.update("DELETE FROM saga_attempts WHERE step_id IN (SELECT step_id FROM saga_steps WHERE intent_id=?)", intent.id());
            case "projection" -> jdbc.update("UPDATE orders SET refund_id='other',refund_status='UNKNOWN' WHERE order_id=?", order);
            case "partial" -> jdbc.update("UPDATE orders SET refund_id=?,refund_status='SUCCEEDED',refund_verified=true WHERE order_id=?", refund, order);
            case "closed" -> jdbc.update("UPDATE saga_obligations SET status='CLOSED',closed_at=clock_timestamp() WHERE order_id=?", order);
            case "ambiguous" -> jdbc.update("""
                    INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id)
                    SELECT gen_random_uuid(),saga_id,order_id,type,owner_service,'other' FROM saga_obligations WHERE order_id=?
                    """, order);
            case "conflict" -> jdbc.update("""
                    INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                        intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,observed_at,command_id,
                        command_payload_hash,evidence_hash,resource_id,amount,currency,received_at)
                    SELECT gen_random_uuid(),order_id,source_service,operation,entity_id,'2',intent_id,payment_attempt_id,
                        'FAILED',payload-'_envelope',payload_hash,hash_schema_version,observed_at,command_id,
                        command_payload_hash,evidence_hash,resource_id,amount,currency,received_at FROM verified_evidence WHERE evidence_id=?
                    """, proof);
            case "recovery" -> jdbc.update("UPDATE sagas SET status='COMPENSATION_FAILED' WHERE order_id=?", order);
            case "branch" -> jdbc.update("UPDATE sagas SET branch='LATE_REFUND' WHERE order_id=?", order);
            default -> throw new AssertionError(fault);
        }
        var before = effects();
        var projection = state();
        var obligations = jdbc.queryForList("SELECT * FROM saga_obligations WHERE order_id=? ORDER BY obligation_id", order);
        assertThat(advance(proof)).isFalse();
        assertThat(effects()).isEqualTo(before);
        assertThat(state()).isEqualTo(projection);
        assertThat(jdbc.queryForList("SELECT * FROM saga_obligations WHERE order_id=? ORDER BY obligation_id", order))
                .isEqualTo(obligations);
    }

    @Test
    void failedProjectionRollsBackClosure() throws Exception {
        prepare(false, false);
        var proof = accept(intent, payment, "SUCCEEDED", 1, "");
        var before = state();
        jdbc.execute("ALTER TABLE orders ADD CONSTRAINT reject_projection CHECK (NOT refund_verified) NOT VALID");
        try {
            assertThatThrownBy(() -> advance(proof))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                    .hasMessageContaining("reject_projection");
            assertThat(state()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE orders DROP CONSTRAINT reject_projection");
        }
        assertThat(advance(proof)).isTrue();
    }
}
