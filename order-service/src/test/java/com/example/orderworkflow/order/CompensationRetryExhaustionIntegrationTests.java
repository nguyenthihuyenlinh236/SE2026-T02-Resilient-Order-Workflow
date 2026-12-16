package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.OrderStateMachine;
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
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                    reservation_id,correlation_id,created_at,updated_at,expire_at)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,
                    clock_timestamp()-interval '15 minutes',clock_timestamp(),clock_timestamp()+interval '5 minutes')
                """, f.order(), f.reservation(), f.order());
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

    private void proof(Fixture f, StoredIntent intent, String resource, String entity, String status, String payload,
            UUID attempt, BigDecimal amount, String hash) {
        jdbc.update("""
                INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,resource_id,
                    evidence_version,intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,
                    command_id,command_payload_hash,evidence_hash,amount,currency,observed_at,received_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?,'canonical-v1',?,?,?,?,?,clock_timestamp(),clock_timestamp())
                """, UUID.randomUUID(), f.order(), attempt == null ? "inventory-service" : "payment-service",
                intent.operation(), entity, resource, UUID.randomUUID().toString(), intent.id(), attempt, status, payload,
                HASH, intent.command(), hash, HASH, amount, amount == null ? null : "VND");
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
    private DurableRetryRepository.Awaited waiter;

    // Seed the preceding branch and owner proofs only. All compensation slots come from production APIs.
    private void fifth(String operation, boolean failure) {
        fixture = order();
        var claim = failure ? persistence.initialClaim(fixture.order(), Duration.ofSeconds(30)).orElseThrow()
                : expiry(fixture);
        if (failure) {
            jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?", fixture.order());
            jdbc.update("UPDATE sagas SET branch='FAILURE',status='COMPENSATING',forward_dispatch_open=false WHERE saga_id=?", fixture.saga());
        }
        owner = new Owner(claim.token(), claim.generation());
        if ("REFUND".equals(operation)) {
            paymentAttempt = captured(fixture, null);
        } else {
            reservation(fixture, "RESERVED");
            var reserve = intent(fixture, "RESERVE", fixture.reservation(), null, null, true);
            proof(fixture, reserve, fixture.reservation(), fixture.reservation(), "RESERVED", "{}", null, null, HASH);
        }
        command = coordinator.materialize(fixture.order(), claim.token(), claim.generation()).createdIntent();
        assertThat(command.operation()).isEqualTo(operation);
        step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, command.id());
        var tick = Duration.ofNanos(1000);
        var config = new OrderRetryPolicyConfig("exhaustion-test", java.util.Collections.nCopies(4, tick),
                Duration.ZERO, tick, tick, tick, Duration.ofSeconds(5), Duration.ofSeconds(30), tick);
        assertThat(retry.enroll(step, owner, config)).isTrue();
        for (int i = 1; i <= 5; i++) {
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
        var refund = "refund-" + fixture.order();
        proof(fixture, new StoredIntent(command.id(), command.commandId(), command.operation(), command.key()),
                payment(fixture), refund, status, "{\"paymentId\":\"%s\",\"refundId\":\"%s\"}"
                        .formatted(payment(fixture), refund), paymentAttempt, TOTAL, command.hash());
        return jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE intent_id=?", UUID.class, command.id());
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
