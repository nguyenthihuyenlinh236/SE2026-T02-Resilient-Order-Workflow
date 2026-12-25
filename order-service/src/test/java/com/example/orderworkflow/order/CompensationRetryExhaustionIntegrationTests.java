package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.ClosureJournal;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.example.orderworkflow.order.service.InventoryCompensationProgress;
import com.example.orderworkflow.order.service.RefundEvidenceProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.orderworkflow.order.repository.ReconciliationReadModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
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
class CompensationRetryExhaustionIntegrationTests {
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
    @Autowired OrderStateRepository orders;
    @Autowired InventoryCompensationProgress inventory;
    @Autowired RefundEvidenceProgress refunds;
    @Autowired ObjectMapper json;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired CompensationIntentCoordinator coordinator;
    @Autowired PlatformTransactionManager transactions;
    @Autowired AutowireCapableBeanFactory beans;

    private void expireLease(Fixture f) {
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, f.saga());
    }

    private record Fixture(String order, String reservation, UUID saga) { }
    private record StoredIntent(UUID id, UUID command, String operation, String key) { }

    private Fixture order() {
        var f = new Fixture("ord-" + UUID.randomUUID(), "res-" + UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("INSERT INTO users(principal_id,status) VALUES (?,'LEGACY_PENDING')", f.order());
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                    reservation_id,correlation_id,created_at,updated_at,expire_at,owner_principal_id)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,
                    clock_timestamp()-interval '15 minutes',clock_timestamp(),clock_timestamp()+interval '5 minutes',?)
                """, f.order(), f.reservation(), f.order(), f.order());
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation)
                VALUES (?,?,'RUNNING','SUCCESS','RESERVE')
                """, f.saga(), f.order());
        return f;
    }

    private void expireDeadline(Fixture f) {
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.order());
    }

    private Claim expiry(Fixture f) {
        expireDeadline(f);
        var token = machine.claimExpired(f.order());
        assertThat(token).isNotNull();
        return jdbc.queryForObject("""
                SELECT claim_token,generation,lease_until FROM sagas WHERE order_id=? AND claim_token=?
                """, (rs, row) -> new Claim(rs.getObject(1, UUID.class), rs.getLong(2), rs.getTimestamp(3).toInstant()),
                f.order(), token);
    }

    private void reservation(Fixture f, String state) {
        jdbc.update("UPDATE orders SET reservation_status=?,reservation_verified=true WHERE order_id=?", state, f.order());
    }

    private static String payment(Fixture f) { return "payment-" + f.order(); }

    private StoredIntent intent(Fixture f, String operation, String resource, String commitId, UUID attempt, boolean sent) {
        var command = UUID.randomUUID();
        var key = "REFUND".equals(operation) ? "payment:refund:" + f.order() + ":" + resource + ":v1"
                : "fixture:" + operation + ":" + command;
        var intent = new StoredIntent(UUID.randomUUID(), command, operation, key);
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,payment_attempt_id,idempotency_key,
                    request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation,status,
                    dispatch_authorized_at,dispatch_generation)
                SELECT ?,saga_id,?,?,?,?,jsonb_build_object('reservationId',?::text,'commitId',?::text),
                    '{}'::jsonb,?,'canonical-v1',generation,?,
                    CASE WHEN ? THEN clock_timestamp() END,CASE WHEN ? THEN generation END
                FROM sagas WHERE saga_id=?
                """, intent.id(), operation, command, attempt, key, resource, commitId, HASH,
                sent ? "DISPATCH_AUTHORIZED" : "AUTHORIZED", sent, sent, f.saga());
        return intent;
    }

    private UUID proof(Fixture f, StoredIntent intent, String resource, String entity, String status, String payload,
            UUID attempt, BigDecimal amount, String hash) {
        UUID evidence = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,resource_id,
                    evidence_version,intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,
                    command_id,command_payload_hash,evidence_hash,amount,currency,observed_at,received_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?,'canonical-v1',?,?,?,?,?,clock_timestamp(),clock_timestamp())
                """, evidence, f.order(), attempt == null ? "inventory-service" : "payment-service",
                intent.operation(), entity, resource, UUID.randomUUID().toString(), intent.id(), attempt, status, payload,
                HASH, intent.command(), hash, HASH, amount, amount == null ? null : "VND");
        return evidence;
    }

    private UUID captured(Fixture f, String evidenceResourceId) {
        var intent = intent(f, "CAPTURE", payment(f), null, null, false);
        var attempt = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency,payment_id,status,debit_evidence,final_at)
                SELECT ?,obligation_id,1,?,?,?,?,'canonical-v1',100.00,'VND',?,'SUCCEEDED','POSTED',clock_timestamp()
                FROM payment_obligations WHERE order_id=?
                """, attempt, intent.command(), intent.id(), intent.key(), HASH, payment(f), f.order());
        jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, intent.id());
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=?,successful_attempt_id=? WHERE order_id=?",
                attempt, attempt, f.order());
        proof(f, intent, evidenceResourceId, attempt.toString(), "SUCCEEDED",
                "{\"paymentId\":\"%s\",\"debitEvidence\":\"POSTED\"}".formatted(payment(f)), attempt, TOTAL, HASH);
        return attempt;
    }

    @Autowired DurableRetryRepository retry;
    private Fixture fixture;
    private Owner owner;
    private UUID step;
    private UUID send;
    private UUID paymentAttempt;
    private Intent command;
    private Intent sibling;
    private DurableRetryRepository.Awaited waiter;

    // Seed the preceding branch and owner proofs only. All compensation slots come from production APIs.
    private void fifth(String operation, boolean failure) {
        fifth(operation, failure, false);
    }

    private void fifth(String operation, boolean failure, boolean bothLanes) {
        fixture = order();
        var claim = failure ? persistence.initialClaim(fixture.order(), Duration.ofSeconds(30)).orElseThrow()
                : expiry(fixture);
        if (failure) {
            jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?", fixture.order());
            jdbc.update("UPDATE sagas SET branch='FAILURE',status='COMPENSATING',forward_dispatch_open=false WHERE saga_id=?", fixture.saga());
        }
        owner = new Owner(claim.token(), claim.generation());
        if ("REFUND".equals(operation) || bothLanes) {
            paymentAttempt = captured(fixture, bothLanes ? payment(fixture) : null);
            if (bothLanes) {
                jdbc.update("""
                        UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_authorized_at=clock_timestamp(),
                            dispatch_generation=issued_generation WHERE payment_attempt_id=? AND operation='CAPTURE'
                        """, paymentAttempt);
            }
        }
        if ("RELEASE".equals(operation) || bothLanes) {
            reservation(fixture, "RESERVED");
            var reserve = intent(fixture, "RESERVE", fixture.reservation(), null, null, true);
            proof(fixture, reserve, fixture.reservation(), fixture.reservation(), "RESERVED", "{}", null, null, HASH);
        }
        var first = materialize();
        if (bothLanes) {
            var second = materialize();
            command = operation.equals(first.operation()) ? first : second;
            sibling = command == first ? second : first;
            var siblingStep = enroll(sibling);
            retry.consume(retry.await(siblingStep, owner).orElseThrow(), owner).orElseThrow();
        } else {
            command = first;
        }
        assertThat(command.operation()).isEqualTo(operation);
        step = enroll(command);
        sendThroughFifth(1);
    }

    private Intent materialize() {
        return coordinator.materialize(fixture.order(), owner.token(), owner.generation()).createdIntent();
    }

    private UUID enroll(Intent intent) {
        UUID id = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intent.id());
        var tick = Duration.ofNanos(1000);
        var config = new OrderRetryPolicyConfig("exhaustion-test", java.util.Collections.nCopies(4, tick),
                Duration.ZERO, tick, tick, tick, Duration.ofSeconds(5), Duration.ofSeconds(30), tick);
        assertThat(retry.enroll(id, owner, config)).isTrue();
        return id;
    }

    private void sendThroughFifth(int firstSend) {
        for (int i = firstSend; i <= 5; i++) {
            waiter = retry.await(step, owner).orElseThrow();
            var started = retry.consume(waiter, owner).orElseThrow();
            assertThat(started.action().name()).isEqualTo("SEND");
            assertThat(started.key()).isEqualTo(command.key());
            assertThat(started.hash()).isEqualTo(command.hash());
            assertThat(started.commandId()).isEqualTo(command.commandId());
            send = started.attemptId();
            if (i < 5) assertThat(complete()).isTrue();
        }
    }

    private boolean complete() {
        return retry.complete(step, owner, send, Observation.TRANSIENT_RESEND_ELIGIBLE, null, "SIMULATED_TEMPORARY");
    }

    private java.util.List<String> businessState() {
        return jdbc.queryForList("""
                SELECT to_jsonb(i)::text FROM saga_intents i WHERE saga_id=?
                UNION ALL SELECT to_jsonb(b)::text FROM saga_obligations b WHERE saga_id=?
                UNION ALL SELECT to_jsonb(p)::text FROM payment_obligations p WHERE order_id=?
                UNION ALL SELECT to_jsonb(a)::text FROM payment_attempts a JOIN payment_obligations p
                    USING(obligation_id) WHERE p.order_id=?
                UNION ALL SELECT to_jsonb(e)::text FROM verified_evidence e WHERE order_id=?
                UNION ALL SELECT to_jsonb(o)::text FROM outbox_events o WHERE order_id=? ORDER BY 1
                """, String.class, fixture.saga(), fixture.saga(), fixture.order(), fixture.order(),
                fixture.order(), fixture.order());
    }

    @Test
    void schemaRejectsChangingTheBoundKey() {
        fifth("REFUND", false);
        var before = snapshot();
        assertThatThrownBy(() -> jdbc.update("UPDATE saga_steps SET idempotency_key='other' WHERE step_id=?", step))
                .hasMessageContaining("saga_steps_intent_identity_fk");
        assertThat(snapshot()).isEqualTo(before);
    }

    private Map<String, Object> snapshot() {
        return jdbc.queryForMap("""
                SELECT to_jsonb(o)::text AS ord,to_jsonb(s)::text AS saga,to_jsonb(st)::text AS step,
                    to_jsonb(a)::text AS attempt FROM orders o JOIN sagas s USING(order_id)
                    JOIN saga_steps st USING(saga_id) JOIN saga_attempts a USING(step_id) WHERE a.attempt_id=?
                """, send);
    }

    @ParameterizedTest
    @CsvSource({"RELEASE,true", "REFUND,true", "RELEASE,false", "REFUND,false"})
    void exhaustsOnlyAtFifthSend(String operation, boolean failure) {
        fifth(operation, failure);
        var before = businessState();
        assertThat(complete()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT o.status=? AND s.status='COMPENSATION_FAILED' AND o.terminal_at IS NULL
                    AND st.status='IN_PROGRESS' AND st.failure_class='TRANSIENT' AND st.attempt_count=5
                    AND st.retry_reason='MAIN_SEND_EXHAUSTED' AND st.last_error='TRANSIENT_RESEND_ELIGIBLE'
                    AND st.retry_phase IS NULL AND st.retry_in_flight IS NULL AND st.retry_waiter IS NULL
                    AND st.next_attempt_at IS NULL AND st.next_query_at IS NULL
                    AND (SELECT count(*) FROM saga_attempts WHERE step_id=st.step_id AND finished_at IS NOT NULL)=5
                    AND NOT EXISTS (SELECT FROM outbox_events WHERE order_id=o.order_id)
                    AND NOT EXISTS (SELECT FROM saga_obligations WHERE saga_id=s.saga_id AND status<>'OPEN')
                FROM orders o JOIN sagas s USING(order_id) JOIN saga_steps st USING(saga_id) WHERE step_id=?
                """, Boolean.class, failure ? "COMPENSATION_FAILED" : "EXPIRING", step)).isTrue();
        assertThat(businessState()).isEqualTo(before);
        var after = snapshot();
        retry = beans.createBean(DurableRetryRepository.class);
        assertThat(complete()).isFalse();
        assertThat(retry.await(step, owner)).isEmpty();
        assertThat(retry.consume(waiter, owner)).isEmpty();
        assertThat(retry.recover(step, owner)).isFalse();
        assertThat(snapshot()).isEqualTo(after);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "IN_PROGRESS"})
    void ambiguousRefundStaysInReconciliation(String value) {
        fifth("REFUND", false);
        assertThat(retry.complete(step, owner, send, Observation.valueOf(value), null, null)).isTrue();
        var report = new ReconciliationReadModel(jdbc, json).find(fixture.order()).orElseThrow();
        assertThat(report.required("unresolved").booleanValue()).isTrue();
        assertThat(report.required("hasVerifiedRefundFailure").booleanValue()).isFalse();
        var scheduled = java.util.stream.StreamSupport.stream(report.required("steps").spliterator(), false)
                .filter(node -> step.toString().equals(node.path("stepId").asText())).findFirst().orElseThrow();
        assertThat(scheduled.required("sendCount").intValue()).isEqualTo(5);
        assertThat(scheduled.required("nextAttemptAt").isNull()).isTrue();
        assertThat(scheduled.required("nextQueryAt").isTextual()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT s.status='COMPENSATING' AND st.failure_class<>'TRANSIENT' AND st.retry_phase<>'SEND'
                FROM saga_steps st JOIN sagas s USING(saga_id) WHERE step_id=?
                """, Boolean.class, step)).isTrue();
    }

    @Test
    void staleOwnerCannotCompleteBeforeOrAfterTakeover() {
        fifth("RELEASE", true);
        expireLease(fixture);
        assertThat(complete()).isFalse();
        var next = persistence.takeoverExpiredLease(fixture.order(), owner.generation(), Duration.ofSeconds(30))
                .orElseThrow();
        var before = snapshot();
        assertThat(complete()).isFalse();
        assertThat(retry.complete(step, new Owner(next.token(), next.generation()), send,
                Observation.TRANSIENT_RESEND_ELIGIBLE, null, "TRANSIENT")).isFalse();
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void concurrentCompletionCommitsExactlyOnce() throws Exception {
        fifth("REFUND", true);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> task = () -> {
                start.await();
                return complete();
            };
            var first = pool.submit(task);
            var second = pool.submit(task);
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isNotEqualTo(second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sagaWriteFailureRollsBackOrderMarkerAndAttempt() {
        fifth("RELEASE", true);
        var before = snapshot();
        jdbc.execute("ALTER TABLE sagas ADD CONSTRAINT reject_exhaustion CHECK (status<>'COMPENSATION_FAILED') NOT VALID");
        try {
            assertThatThrownBy(this::complete).hasMessageContaining("reject_exhaustion");
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE sagas DROP CONSTRAINT reject_exhaustion");
        }
        assertThat(complete()).isTrue();
    }

    @Test
    void captureBecomesUnresolvedBeforeCompletion() {
        fifth("RELEASE", false);
        jdbc.update("UPDATE orders SET capture_status='UNKNOWN' WHERE order_id=?", fixture.order());
        var before = snapshot();
        assertThatThrownBy(this::complete).isInstanceOf(IllegalStateException.class);
        assertThat(snapshot()).isEqualTo(before);
    }

    private UUID refundEvidence(String status) {
        return refundEvidence(command, status);
    }

    private UUID refundEvidence(Intent intent, String status) {
        var refund = "refund-" + fixture.order();
        return proof(fixture, identity(intent), payment(fixture), refund, status,
                json.createObjectNode().put("paymentId", payment(fixture)).put("refundId", refund).toString(),
                paymentAttempt, TOTAL, intent.hash());
    }

    private static StoredIntent identity(Intent intent) {
        return new StoredIntent(intent.id(), intent.commandId(), intent.operation(), intent.key());
    }

    private UUID releaseEvidence(Intent intent) {
        return releaseEvidence(intent, intent.hash());
    }

    private UUID releaseEvidence(Intent intent, String hash) {
        var payload = json.createObjectNode().put("reservationId", fixture.reservation())
                .put("reservationStatus", "RELEASED");
        payload.putObject("_envelope").put("sourceService", "inventory-service").put("operation", "RELEASE")
                .put("orderId", fixture.order()).put("intentId", intent.id().toString())
                .put("commandId", intent.commandId().toString()).put("commandPayloadHash", hash)
                .put("status", "RELEASED").put("resourceId", fixture.reservation())
                .putNull("attemptId").putNull("amount").putNull("currency");
        return proof(fixture, identity(intent), fixture.reservation(), fixture.reservation(), "RELEASED",
                payload.toString(), null, null, hash);
    }

    private boolean apply(Intent intent, UUID evidence) {
        return "REFUND".equals(intent.operation())
                ? refunds.advance(fixture.order(), owner.token(), owner.generation(), evidence)
                : inventory.advance(fixture.order(), owner.token(), owner.generation(), evidence);
    }

    @ParameterizedTest
    @CsvSource({"RELEASE,true", "REFUND,false"})
    void restoresBeforeSiblingClosureAndLetsItsOrdinaryEvidenceWriterProgress(String operation, boolean failure) {
        fifth(operation, failure, true);
        assertThat(complete()).isTrue();
        UUID exhaustedProof = failure ? releaseEvidence(command) : refundEvidence("SUCCEEDED");
        UUID siblingProof = failure ? refundEvidence(sibling, "SUCCEEDED") : releaseEvidence(sibling);
        var before = snapshot();
        var unchanged = dispatchState();
        assertThat(apply(sibling, siblingProof)).isFalse();

        assertThat(apply(command, exhaustedProof)).isTrue();
        assertSagaState(failure ? "COMPENSATING" : "EXPIRING", "COMPENSATING");
        assertThat(openObligations()).containsExactly(failure ? "PAYMENT_REFUND" : "INVENTORY_RELEASE");
        assertThat(snapshot()).containsEntry("step", before.get("step")).containsEntry("attempt", before.get("attempt"));
        assertThat(dispatchState()).isEqualTo(unchanged);
        assertThat(restorationAudits()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT evidence_ids=ARRAY[?::uuid] AND new_state->>'sendAttemptId'=?::text
                    AND new_state->>'intentId'=?::text AND new_state->>'generation'=?::text
                FROM saga_audit WHERE order_id=? AND action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'
                """, Boolean.class, exhaustedProof, send, command.id(), owner.generation(), fixture.order())).isTrue();
        var report = new ReconciliationReadModel(jdbc, json).find(fixture.order()).orElseThrow();
        assertThat(report.path("audit").findValuesAsText("action"))
                .containsOnlyOnce("COMPENSATION_RESTORED_AFTER_EXHAUSTION");
        assertThat(report.path("audit").findValues("evidenceIds").stream()
                .anyMatch(ids -> exhaustedProof.toString().equals(ids.path(0).asText()))).isTrue();
        var replay = snapshot();
        assertThat(apply(command, exhaustedProof)).isTrue();
        assertThat(snapshot()).isEqualTo(replay);
        assertThat(restorationAudits()).isEqualTo(1);
        assertThat(failure ? machine.fail(fixture.order(), owner.token(), owner.generation())
                : machine.expire(fixture.order(), owner.token(), owner.generation())).isNotEqualTo(OrderStateMachine.Transition.APPLIED);
        assertThat(apply(sibling, siblingProof)).isTrue();
        assertThat(openObligations()).isEmpty();
        assertThat(dispatchState()).isEqualTo(unchanged);
        assertThat(retry.await(step, owner)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void separateExhaustionRequiresItsOwnEvidenceAndRestoresOnlyOnce(boolean additionalCommitHold) {
        fifth("RELEASE", false, true);
        // Finish the sibling's remaining sends first, then seed a second failed hold using the real exhaustion writer.
        var release = command;
        UUID releaseStep = step;
        UUID releaseSend = send;
        command = sibling;
        step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, command.id());
        send = jdbc.queryForObject("SELECT retry_in_flight FROM saga_steps WHERE step_id=?", UUID.class, step);
        assertThat(complete()).isTrue();
        sendThroughFifth(2);
        assertThat(complete()).isTrue();
        jdbc.update("UPDATE sagas SET status='COMPENSATING' WHERE saga_id=?", fixture.saga());
        var refund = command;
        command = release;
        step = releaseStep;
        send = releaseSend;
        assertThat(complete()).isTrue();

        UUID releaseProof = releaseEvidence(release);
        assertThat(apply(release, releaseProof)).isTrue();
        assertSagaState("EXPIRING", "COMPENSATION_FAILED");
        assertThat(openObligations()).containsExactly("PAYMENT_REFUND");
        assertThat(restorationAudits()).isZero();
        var after = snapshot();
        assertThat(apply(release, releaseProof)).isTrue();
        assertThat(snapshot()).isEqualTo(after);
        assertThat(reevaluate(releaseProof)).isFalse();

        var commit = additionalCommitHold ? dispatchedCommit() : null;
        assertThat(apply(refund, refundEvidence(refund, "SUCCEEDED"))).isTrue();
        if (commit != null) {
            assertSagaState("EXPIRING", "COMPENSATION_FAILED");
            assertThat(reevaluate(releaseProof)).isFalse();
            recordCommitClosure(commit, owner.generation());
            assertThat(reevaluate(releaseProof)).isTrue();
        }
        assertSagaState("EXPIRING", "COMPENSATING");
        assertThat(openObligations()).isEmpty();
        assertThat(restorationAudits()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"capture", "commit", "failed-refund", "conflicting-refund"})
    void safetyAndManualHoldsPreventRestoration(String hold) {
        boolean refund = "commit".equals(hold);
        fifth(refund ? "REFUND" : "RELEASE", false, true);
        assertThat(complete()).isTrue();
        switch (hold) {
            case "capture" -> jdbc.update(
                    "UPDATE payment_obligations SET successful_attempt_id=NULL WHERE order_id=?", fixture.order());
            case "commit" -> intent(fixture, "COMMIT", fixture.reservation(), "commit-open", null, true);
            case "failed-refund" -> refundEvidence(sibling, "FAILED");
            case "conflicting-refund" -> {
                refundEvidence(sibling, "FAILED");
                refundEvidence(sibling, "SUCCEEDED");
            }
            default -> throw new AssertionError(hold);
        }
        UUID evidence = refund ? refundEvidence("SUCCEEDED") : releaseEvidence(command);
        assertThat(apply(command, evidence)).isEqualTo(!"capture".equals(hold));
        assertSagaState("EXPIRING", "COMPENSATION_FAILED");
        assertThat(restorationAudits()).isZero();
        if (!"capture".equals(hold)) {
            assertThat(openObligations()).containsExactly(refund ? "INVENTORY_RELEASE" : "PAYMENT_REFUND");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "fifth-generation", "contradictory", "stale"})
    void rejectsInvalidExhaustedProofWithoutMutation(String fault) {
        fifth("RELEASE", true, true);
        assertThat(complete()).isTrue();
        UUID evidence = releaseEvidence(command, "identity".equals(fault) ? HASH : command.hash());
        switch (fault) {
            case "fifth-generation" -> jdbc.update(
                    "UPDATE saga_attempts SET slot_generation=slot_generation+1 WHERE attempt_id=?", send);
            case "contradictory" -> proof(fixture, identity(command), fixture.reservation(), fixture.reservation(),
                    "FAILED", "{}", null, null, command.hash());
            case "stale" -> {
                expireLease(fixture);
                persistence.takeoverExpiredLease(fixture.order(), owner.generation(), Duration.ofSeconds(30)).orElseThrow();
            }
            default -> { }
        }
        var before = snapshot();
        var business = businessState();
        assertThat(apply(command, evidence)).isFalse();
        assertThat(snapshot()).isEqualTo(before);
        assertThat(businessState()).isEqualTo(business);
        assertThat(restorationAudits()).isZero();
    }

    @Test
    void successorAppliesHistoricalProofWithoutTakingOverTheOldSend() {
        fifth("RELEASE", true, true);
        assertThat(complete()).isTrue();
        UUID evidence = releaseEvidence(command);
        expireLease(fixture);
        assertThat(apply(command, evidence)).isFalse();
        var next = persistence.takeoverExpiredLease(fixture.order(), owner.generation(), Duration.ofSeconds(30))
                .orElseThrow();
        assertThat(apply(command, evidence)).isFalse();
        owner = new Owner(next.token(), next.generation());
        var original = dispatchState();
        assertThat(apply(command, evidence)).isTrue();
        assertSagaState("COMPENSATING", "COMPENSATING");
        assertThat(dispatchState()).isEqualTo(original);
        assertThat(restorationAudits()).isEqualTo(1);
    }

    @Test
    void exhaustedRefundWithFinalFailureCannotApplyContradictorySuccess() {
        fifth("REFUND", false, true);
        assertThat(complete()).isTrue();
        UUID failure = refundEvidence("FAILED");
        assertThat(apply(command, failure)).isFalse();
        UUID success = refundEvidence("SUCCEEDED");
        var before = snapshot();
        var business = businessState();
        assertThat(apply(command, success)).isFalse();
        assertThat(snapshot()).isEqualTo(before);
        assertThat(businessState()).isEqualTo(business);
        assertThat(restorationAudits()).isZero();
    }

    @Test
    void auditFailureRollsBackClosureAndTwoCallersThenRestoreOnce() throws Exception {
        fifth("REFUND", false, true);
        assertThat(complete()).isTrue();
        UUID evidence = refundEvidence("SUCCEEDED");
        var before = snapshot();
        var business = businessState();
        jdbc.execute("""
                ALTER TABLE saga_audit ADD CONSTRAINT reject_restoration
                CHECK (action<>'COMPENSATION_RESTORED_AFTER_EXHAUSTION') NOT VALID
                """);
        try {
            assertThatThrownBy(() -> apply(command, evidence)).hasMessageContaining("reject_restoration");
            assertThat(snapshot()).isEqualTo(before);
            assertThat(businessState()).isEqualTo(business);
        } finally {
            jdbc.execute("ALTER TABLE saga_audit DROP CONSTRAINT reject_restoration");
        }

        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> task = () -> {
                start.await();
                return apply(command, evidence);
            };
            var first = pool.submit(task);
            var second = pool.submit(task);
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(restorationAudits()).isEqualTo(1);
        assertSagaState("EXPIRING", "COMPENSATING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reevaluatesOnlyAfterVerifiedCommitClosureWithoutChangingReplay(boolean failure) {
        fifth("REFUND", failure, true);
        assertThat(complete()).isTrue();
        var commit = dispatchedCommit();
        UUID evidence = closeExhaustedRefundWhileHeld();
        assertThat(reevaluate(evidence)).isFalse();
        recordCommitClosure(commit, owner.generation());
        var closed = snapshot();
        var business = businessState();
        var dispatch = dispatchState();

        assertThat(apply(command, evidence)).isTrue();
        assertThat(snapshot()).isEqualTo(closed);
        assertThat(businessState()).isEqualTo(business);
        assertThat(restorationAudits()).isZero();
        assertThat(reevaluate(evidence)).isTrue();
        assertSagaState(failure ? "COMPENSATING" : "EXPIRING", "COMPENSATING");
        assertThat(openObligations()).containsExactly("INVENTORY_RELEASE");
        assertThat(snapshot()).containsEntry("step", closed.get("step")).containsEntry("attempt", closed.get("attempt"));
        assertThat(businessState()).isEqualTo(business);
        assertThat(dispatchState()).isEqualTo(dispatch);
        assertThat(retry.await(step, owner)).isEmpty();
        var restored = snapshot();
        assertThat(reevaluate(evidence)).isFalse();
        assertThat(apply(command, evidence)).isTrue();
        assertThat(snapshot()).isEqualTo(restored);
        assertThat(restorationAudits()).isEqualTo(1);

        if (!failure) {
            assertThat(apply(sibling, releaseEvidence(sibling))).isTrue();
            assertThat(machine.expire(fixture.order(), owner.token(), owner.generation()))
                    .isEqualTo(OrderStateMachine.Transition.APPLIED);
            var terminal = snapshot();
            var terminalBusiness = businessState();
            assertThat(reevaluate(evidence)).isFalse();
            assertThat(snapshot()).isEqualTo(terminal);
            assertThat(businessState()).isEqualTo(terminalBusiness);
        }
    }

    @Test
    void reevaluationWaitsForEveryCommitAndRejectsUnderGenerationAndUnrelatedEvidence() {
        fifth("REFUND", false, true);
        assertThat(complete()).isTrue();
        owner = takeover();
        var first = dispatchedCommit();
        var second = dispatchedCommit();
        UUID evidence = closeExhaustedRefundWhileHeld();
        var held = snapshot();
        assertThatThrownBy(() -> recordCommitClosure(first, owner.generation() - 1))
                .hasMessageContaining("original dispatch identity");
        assertThat(reevaluate(evidence)).isFalse();
        UUID firstProof = recordCommitClosure(first, owner.generation());
        assertThat(reevaluate(firstProof)).isFalse();
        assertThat(reevaluate(releaseEvidence(sibling))).isFalse();
        assertThat(reevaluate(evidence)).isFalse();
        assertThat(snapshot()).isEqualTo(held);
        recordCommitClosure(second, owner.generation());
        assertThat(reevaluate(evidence)).isTrue();
        assertThat(restorationAudits()).isEqualTo(1);
    }

    @Test
    void validClosedProofStillRequiresAnExactHistoricalSendAndCurrentClaim() {
        fifth("REFUND", false, true);
        assertThat(complete()).isTrue();
        var commit = dispatchedCommit();
        UUID evidence = closeExhaustedRefundWhileHeld();
        recordCommitClosure(commit, owner.generation());

        jdbc.update("UPDATE saga_attempts SET slot_generation=slot_generation+1 WHERE attempt_id=?", send);
        var invalid = snapshot();
        assertThat(reevaluate(evidence)).isFalse();
        assertThat(snapshot()).isEqualTo(invalid);
        jdbc.update("UPDATE saga_attempts SET slot_generation=slot_generation-1 WHERE attempt_id=?", send);

        var stale = owner;
        expireLease(fixture);
        assertThat(reevaluate(evidence)).isFalse();
        owner = newOwnerAfterExpiry();
        assertThat(orders.reevaluateExhaustedCompensation(fixture.order(), stale.token(), stale.generation(),
                evidence, Duration.ofSeconds(1))).isFalse();
        var before = dispatchState();
        assertThat(reevaluate(evidence)).isTrue();
        assertThat(dispatchState()).isEqualTo(before);
        assertThat(restorationAudits()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CAPTURE", "FAILED", "CONFLICT"})
    void closedProofDoesNotBypassAnIndependentCaptureOrManualRefundHold(String hold) {
        UUID evidence;
        if ("CAPTURE".equals(hold)) {
            fifth("REFUND", false, true);
            assertThat(complete()).isTrue();
            var commit = dispatchedCommit();
            evidence = closeExhaustedRefundWhileHeld();
            recordCommitClosure(commit, owner.generation());
            jdbc.update("UPDATE payment_obligations SET successful_attempt_id=NULL WHERE order_id=?", fixture.order());
        } else {
            fifth("RELEASE", false, true);
            assertThat(complete()).isTrue();
            refundEvidence(sibling, "FAILED");
            if ("CONFLICT".equals(hold)) refundEvidence(sibling, "SUCCEEDED");
            evidence = releaseEvidence(command);
            assertThat(apply(command, evidence)).isTrue();
        }
        var before = snapshot();
        assertThat(reevaluate(evidence)).isFalse();
        assertThat(snapshot()).isEqualTo(before);
        assertThat(restorationAudits()).isZero();
        assertSagaState("EXPIRING", "COMPENSATION_FAILED");
    }

    @Test
    void reevaluationAuditFailurePreservesEarlierClosureAndConcurrentCallersRestoreOnce() throws Exception {
        fifth("REFUND", true, true);
        assertThat(complete()).isTrue();
        var commit = dispatchedCommit();
        UUID evidence = closeExhaustedRefundWhileHeld();
        recordCommitClosure(commit, owner.generation());
        var before = snapshot();
        var closed = businessState();
        jdbc.execute("""
                ALTER TABLE saga_audit ADD CONSTRAINT reject_reevaluation
                CHECK (action<>'COMPENSATION_RESTORED_AFTER_EXHAUSTION') NOT VALID
                """);
        try {
            assertThatThrownBy(() -> reevaluate(evidence)).hasMessageContaining("reject_reevaluation");
            assertThat(snapshot()).isEqualTo(before);
            assertThat(businessState()).isEqualTo(closed);
            assertThat(openObligations()).containsExactly("INVENTORY_RELEASE");
        } finally {
            jdbc.execute("ALTER TABLE saga_audit DROP CONSTRAINT reject_reevaluation");
        }
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> task = () -> {
                start.await();
                return reevaluate(evidence);
            };
            var first = pool.submit(task);
            var second = pool.submit(task);
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isNotEqualTo(second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertSagaState("COMPENSATING", "COMPENSATING");
        assertThat(restorationAudits()).isEqualTo(1);
        assertThat(businessState()).isEqualTo(closed);
    }

    private boolean reevaluate(UUID proof) {
        return orders.reevaluateExhaustedCompensation(fixture.order(), owner.token(), owner.generation(),
                proof, Duration.ofSeconds(1));
    }

    private Owner takeover() {
        expireLease(fixture);
        return newOwnerAfterExpiry();
    }

    private Owner newOwnerAfterExpiry() {
        var next = persistence.takeoverExpiredLease(fixture.order(), owner.generation(), Duration.ofSeconds(30))
                .orElseThrow();
        return new Owner(next.token(), next.generation());
    }

    private StoredIntent dispatchedCommit() {
        return intent(fixture, "COMMIT", fixture.reservation(), "commit-" + UUID.randomUUID(), null, true);
    }

    private UUID recordCommitClosure(StoredIntent commit, long generation) {
        Instant at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        String resource = fixture.reservation();
        UUID id = UUID.randomUUID();
        var evidence = new Evidence(id, commit.id(), commit.command(), null, resource, "inventory-service",
                "COMMIT", resource, id.toString(), "NO_EFFECT", "{}", HASH, "e".repeat(64),
                "canonical-v1", null, null, null, at);
        String key = "closure:inventory-service:COMMIT:" + commit.command() + ":" + resource + ":v1";
        assertThat(persistence.recordClosureEvidence(fixture.order(), evidence,
                new ClosureJournal("closure-" + commit.id(), key, generation, at, null))).isTrue();
        com.example.orderworkflow.order.DownstreamClosureFixture.observe(jdbc, id);
        return id;
    }

    private UUID closeExhaustedRefundWhileHeld() {
        UUID evidence = refundEvidence("SUCCEEDED");
        assertThat(reevaluate(evidence)).isFalse();
        assertThat(apply(command, evidence)).isTrue();
        assertThat(openObligations()).containsExactly("INVENTORY_RELEASE");
        assertThat(restorationAudits()).isZero();
        return evidence;
    }

    private void assertSagaState(String orderStatus, String sagaStatus) {
        assertThat(jdbc.queryForObject("""
                SELECT o.status=? AND s.status=? AND NOT s.forward_dispatch_open AND o.terminal_at IS NULL
                FROM orders o JOIN sagas s USING(order_id) WHERE o.order_id=?
                """, Boolean.class, orderStatus, sagaStatus, fixture.order())).isTrue();
    }

    private java.util.List<String> openObligations() {
        return jdbc.queryForList("SELECT type FROM saga_obligations WHERE saga_id=? AND status='OPEN' ORDER BY type",
                String.class, fixture.saga());
    }

    private long restorationAudits() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM saga_audit WHERE order_id=? AND action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'
                """, Long.class, fixture.order());
    }

    private java.util.List<String> dispatchState() {
        return jdbc.queryForList("""
                SELECT to_jsonb(i)::text FROM saga_intents i WHERE saga_id=?
                UNION ALL SELECT to_jsonb(a)::text FROM saga_attempts a JOIN saga_steps USING(step_id) WHERE saga_id=?
                UNION ALL SELECT to_jsonb(o)::text FROM outbox_events o WHERE order_id=? ORDER BY 1
                """, String.class, fixture.saga(), fixture.saga(), fixture.order());
    }

    @Test
    void reconciliationCapsHistoryBeforeAggregationAndDoesNotExposePrivateAuditState() {
        var reader = new ReconciliationReadModel(jdbc, json);
        var target = order();
        var other = order();
        String canary = "private-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,actor_id,action,correlation_id,
                    old_state,new_state,happened_at,evidence_ids)
                SELECT gen_random_uuid(),?,?,'WORKER',?,'RECOVERY','trace',
                    jsonb_build_object('private',?::text),jsonb_build_object('private',?::text),
                    transaction_timestamp(),array_fill(gen_random_uuid(),ARRAY[21])
                FROM generate_series(1,21)
                """, target.saga(), target.order(), canary, canary, canary);
        assertThatThrownBy(() -> reader.find(target.order(), -1)).isInstanceOf(IllegalArgumentException.class);
        var first = reader.find(target.order()).orElseThrow();
        var second = reader.find(target.order(), 1).orElseThrow();
        assertThat(first.required("audit").size()).isEqualTo(20);
        assertThat(first.at("/hasMore/audit").booleanValue()).isTrue();
        assertThat(first.at("/audit/0/evidenceIds").size()).isEqualTo(20);
        assertThat(first.at("/audit/0/evidenceIdsTruncated").booleanValue()).isTrue();
        assertThat(second.required("audit").size()).isOne();
        assertThat(second.at("/hasMore/audit").booleanValue()).isFalse();
        assertThat(first.toString().contains(canary) || second.toString().contains(canary)).isFalse();
        assertThat(first.equals(reader.find(target.order(), 0).orElseThrow())).isTrue();
        var ids = new java.util.ArrayList<>(first.findValuesAsText("auditId"));
        ids.addAll(second.findValuesAsText("auditId"));
        assertThat(ids).isEqualTo(jdbc.queryForList("""
                SELECT audit_id::text FROM saga_audit WHERE order_id=? ORDER BY happened_at,saga_audit.audit_id
                """, String.class, target.order()));
        assertThat(reader.find(other.order()).orElseThrow().required("audit").size()).isZero();
        assertThat(reader.find(target.order(), Integer.MAX_VALUE).orElseThrow().required("audit").size()).isZero();
    }

    @Test
    void reconciliationIsOrderScopedAndReportsFinalRefundWithoutExposingAuthority() {
        var reader = new ReconciliationReadModel(jdbc, json);
        var other = order();
        assertThat(reader.find("missing-" + other.order())).isEmpty();
        fifth("REFUND", false);
        UUID proof = refundEvidence("FAILED");
        assertThat(retry.complete(step, owner, send, Observation.FAILED, proof, null)).isTrue();
        var before = snapshot();
        var business = businessState();
        var view = reader.find(fixture.order()).orElseThrow();
        assertThat(view.required("paymentAttempts").size()).isOne();
        assertThat(view.at("/paymentObligation/successfulAttemptId").asText())
                .isEqualTo(view.at("/paymentAttempts/0/attemptId").asText());
        assertThat(view.path("hasVerifiedRefundFailure").asBoolean()).isTrue();
        assertThat(view.path("unresolved").asBoolean()).isTrue();
        assertThat(view.path("steps").findValuesAsText("reason")).contains("MANUAL_INTERVENTION");
        assertThat(view.path("evidence").findValuesAsText("evidenceId")).containsOnlyOnce(proof.toString());
        assertThat(view.path("obligations").findValuesAsText("type")).contains("PAYMENT_REFUND");
        assertThat(view.toString().contains(owner.token().toString())).as("claim redaction").isFalse();
        assertThat(reader.find(fixture.order()).orElseThrow().equals(view)).isTrue();
        assertThat(before.equals(snapshot())).as("diagnostic read cannot mutate recovery").isTrue();
        assertThat(business.equals(businessState())).as("obligations and evidence unchanged").isTrue();
        var untouched = reader.find(other.order()).orElseThrow();
        for (String field : java.util.List.of("steps", "obligations", "audit", "evidence")) {
            assertThat(untouched.required(field).size()).isZero();
        }
        assertThat(untouched.required("hasVerifiedRefundFailure").booleanValue()).isFalse();
    }

    @Test
    void failedRefundRemainsManualUnderOriginalKey() {
        fifth("REFUND", false);
        var evidence = refundEvidence("FAILED");
        assertThat(complete()).isFalse();
        assertThat(retry.complete(step, owner, send, Observation.FAILED, evidence, null)).isTrue();
        assertThat(jdbc.queryForObject("SELECT retry_reason FROM saga_steps WHERE step_id=?", String.class, step))
                .isEqualTo("MANUAL_INTERVENTION");
        assertThat(coordinator.materialize(fixture.order(), owner.token(), owner.generation()).decision().reason())
                .isEqualTo("REFUND_MANUAL");
        assertThat(retry.await(step, owner)).isEmpty();
    }

    @Test
    void evidenceWinnerPreventsExhaustionEvenWhenCompletionAlreadyWaiting() throws Exception {
        fifth("REFUND", false);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var result = new TransactionTemplate(transactions).execute(tx -> {
                int pid = jdbc.queryForObject("SELECT pg_backend_pid() FROM orders WHERE order_id=? FOR UPDATE",
                        Integer.class, fixture.order());
                var blocked = pool.submit(this::complete);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!jdbc.queryForObject("""
                        SELECT EXISTS(SELECT FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, pid)) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                }
                refundEvidence("SUCCEEDED");
                return blocked;
            });
            assertThat(result.get(10, TimeUnit.SECONDS)).isFalse();
            assertThat(jdbc.queryForObject("SELECT retry_in_flight FROM saga_steps WHERE step_id=?", UUID.class, step))
                    .isEqualTo(send);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lateSuccessDoesNotRestoreAnExecutableSlot() {
        fifth("REFUND", false);
        assertThat(complete()).isTrue();
        var before = snapshot();
        refundEvidence("SUCCEEDED");
        assertThat(complete()).isFalse();
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"branch", "hash", "generation", "unresolved", "history", "late"})
    void mismatchedSendOrEvidenceFailsClosed(String fault) {
        fifth("REFUND", false);
        switch (fault) {
            case "branch" -> jdbc.update("UPDATE sagas SET branch='SUCCESS' WHERE saga_id=?", fixture.saga());
            case "hash" -> jdbc.update("UPDATE saga_steps SET payload_hash=? WHERE step_id=?", HASH, step);
            case "generation" -> jdbc.update("UPDATE saga_attempts SET slot_generation=slot_generation+1 WHERE attempt_id=?", send);
            case "history" -> jdbc.update("DELETE FROM saga_attempts WHERE step_id=? AND sequence_no=2", step);
            case "late" -> jdbc.update("UPDATE sagas SET branch='LATE_REFUND' WHERE saga_id=?", fixture.saga());
            case "unresolved" -> refundEvidence("IN_PROGRESS");
        }
        var before = snapshot();
        assertThat(complete()).isFalse();
        assertThat(snapshot()).isEqualTo(before);
    }
}
