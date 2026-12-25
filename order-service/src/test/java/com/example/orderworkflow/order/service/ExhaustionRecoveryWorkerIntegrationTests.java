package com.example.orderworkflow.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExhaustionCursor;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.ClosureJournal;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.service.RecoveryCoordinator.ExhaustionPage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "management.health.rabbit.enabled=false"})
public class ExhaustionRecoveryWorkerIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final Duration INTERVAL = Duration.ofSeconds(5);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(1);
    private static final String HASH = "a".repeat(64);
    private static final BigDecimal TOTAL = new BigDecimal("100.00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired RecoveryCoordinator coordinator;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired SagaRepository sagas;
    @Autowired DurableRetryRepository retry;
    @Autowired CompensationIntentCoordinator compensation;
    @Autowired RefundEvidenceProgress refunds;

    @Test
    void disabledContextRegistersNoWorker() {
        var delegate = mock(RecoveryCoordinator.class);
        new ApplicationContextRunner().withUserConfiguration(ExhaustionRecoveryConfiguration.class)
                .withBean(RecoveryCoordinator.class, () -> delegate)
                .run(context -> assertThat(context).doesNotHaveBean(ExhaustionRecoveryWorker.class));
        verifyNoInteractions(delegate);
    }

    @ParameterizedTest
    @ValueSource(strings = {"order.exhaustion-recovery.page-size=21",
            "order.exhaustion-recovery.page-size=0", "order.exhaustion-recovery.scan-interval=1s",
            "order.exhaustion-recovery.claim-lease=0s", "order.gate.lock-timeout=0s"})
    void rejectsInvalidEnabledConfiguration(String property) {
        String rejection = property.contains("page-size") || property.contains("lock-timeout")
                ? "Invalid exhaustion recovery page size or timeout"
                : "Exhaustion recovery requires the approved 5s scan and 30s lease";
        context(mock(RecoveryCoordinator.class)).withPropertyValues(property)
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage(rejection));
    }

    @Test
    void onePagePerTickRetainsCursorOnFailureAndWrapsOnNextTick() {
        var delegate = mock(RecoveryCoordinator.class);
        var next = new ExhaustionCursor(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var inputs = new java.util.ArrayList<ExhaustionCursor>();
        when(delegate.runExhaustionPage(org.mockito.ArgumentMatchers.nullable(ExhaustionCursor.class),
                org.mockito.ArgumentMatchers.eq(20), org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.eq(LEASE), org.mockito.ArgumentMatchers.eq(LOCK_TIMEOUT),
                org.mockito.ArgumentMatchers.eq(Map.of()))).thenAnswer(call -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    inputs.add(call.getArgument(0));
                    return switch (inputs.size()) {
                        case 1, 4 -> new ExhaustionPage(List.of(), next, Map.of());
                        case 2 -> throw new IllegalStateException("simulated page failure");
                        default -> new ExhaustionPage(List.of(), null, Map.of());
                    };
                });
        var worker = worker(delegate);
        worker.start();
        try {
            worker.tick();
            assertThat(inputs).hasSize(1);
            worker.tick();
            worker.tick();
            assertThat(inputs).containsExactly(null, next, next);
            worker.tick();
            assertThat(inputs).containsExactly(null, next, next, null);
        } finally {
            worker.stop();
        }
        worker.start();
        try {
            worker.tick();
            assertThat(inputs).hasSize(5);
            assertThat(inputs.get(4)).isNull();
        } finally {
            worker.stop();
        }
    }

    @Test
    void enabledContextSchedulesOnPrivateThreadSuppressesOverlapAndStopsCleanly() throws Exception {
        var delegate = mock(RecoveryCoordinator.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        var lane = new AtomicReference<java.util.concurrent.ScheduledExecutorService>();
        var calls = new AtomicInteger();
        when(delegate.runExhaustionPage(null, 20, 1, LEASE, LOCK_TIMEOUT, Map.of())).thenAnswer(call -> {
            calls.incrementAndGet();
            thread.set(Thread.currentThread());
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new ExhaustionPage(List.of(), null, Map.of());
        });
        context(delegate).run(context -> {
            var worker = context.getBean(ExhaustionRecoveryWorker.class);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var scheduler = (org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler)
                    org.springframework.test.util.ReflectionTestUtils.getField(worker, "scheduler");
            lane.set(scheduler.getScheduledExecutor());
            assertThat(thread.get().getName()).startsWith("order-exhaustion-recovery-");
            assertThat(context).doesNotHaveBean(org.springframework.scheduling.TaskScheduler.class);
            worker.tick();
            assertThat(calls).hasValue(1);
            release.countDown();
        });
        // Executor termination is published before the last platform thread returns from run().
        assertThat(lane.get().isTerminated()).isTrue();
        thread.get().join(1_000);
        assertThat(thread.get().isAlive()).isFalse();
        assertThat(calls).hasValue(1);
    }

    @Test
    void restartAndConcurrentWorkersUsePostgresFencingAndLeaveOrdinaryLaneIndependent() throws Exception {
        var work = exhausted();
        var saga = work.saga();
        var normal = saga("ordinary");
        UUID ordinary = step(normal, "ordinary");
        assertThat(retry.enroll(ordinary, normal.owner(), OrderRetryPolicyConfig.demo())).isTrue();
        retry.await(ordinary, normal.owner()).orElseThrow();
        var before = snapshot(work);
        var ordinaryBefore = jdbc.queryForMap("""
                SELECT st.command_id,st.idempotency_key,st.payload_hash,st.attempt_count,st.query_count,
                    st.retry_config::text,st.next_attempt_at FROM saga_steps st WHERE step_id=?
                """, ordinary);
        var blocked = worker(coordinator);
        blocked.start();
        try {
            blocked.tick();
            assertThat(audits(saga)).isZero();
            closeCommit(work);
            blocked.tick(); // Even now the foreign live claim is protected.
            assertThat(audits(saga)).isZero();
        } finally {
            blocked.stop();
        }
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id IN (?,?)
                """, saga.sagaId(), normal.sagaId());
        var first = worker(coordinator);
        var second = worker(coordinator);
        var ordinaryWorker = new OrdinaryRecoveryWorker(coordinator, INTERVAL, LEASE, 20, 5);
        var pool = Executors.newFixedThreadPool(3);
        first.start();
        second.start();
        ordinaryWorker.start();
        try {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> { start.await(); first.tick(); return null; });
            var b = pool.submit(() -> { start.await(); second.tick(); return null; });
            var c = pool.submit(() -> { start.await(); ordinaryWorker.tick(); return null; });
            start.countDown();
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
            c.get(10, TimeUnit.SECONDS);
        } finally {
            first.stop();
            second.stop();
            ordinaryWorker.stop();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(audits(saga)).isOne();
        assertThat(jdbc.queryForMap("SELECT generation,status FROM sagas WHERE saga_id=?", saga.sagaId()))
                .containsEntry("generation", saga.owner().generation() + 1)
                .containsEntry("status", "COMPENSATING");
        assertThat(snapshot(work)).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT generation,status FROM sagas WHERE saga_id=?", normal.sagaId()))
                .containsEntry("generation", normal.owner().generation() + 1).containsEntry("status", "RUNNING");
        assertThat(jdbc.queryForMap("""
                SELECT command_id,idempotency_key,payload_hash,attempt_count,query_count,
                    retry_config::text,next_attempt_at FROM saga_steps WHERE step_id=?
                """, ordinary)).isEqualTo(ordinaryBefore);
        assertThat(jdbc.queryForObject("SELECT retry_waiter FROM saga_steps WHERE step_id=?", UUID.class, ordinary))
                .isNull();
        assertThat(sagas.findAttempts(ordinary)).isEmpty();
        assertThat(audits(normal)).isZero();
    }

    /** Reuse the exact exhausted Refund proof fixture in the isolated restart JVM. */
    public static void prepareRestartProof(AutowireCapableBeanFactory beans) {
        var fixture = new ExhaustionRecoveryWorkerIntegrationTests();
        beans.autowireBean(fixture);
        var work = fixture.exhausted();
        fixture.closeCommit(work);
        assertThat(fixture.audits(work.saga())).isZero();
        var saga = work.saga();
        assertThat(fixture.persistence.renewLease(saga.id(), saga.owner().token(), saga.owner().generation(), LEASE))
                .isPresent();
    }

    private ApplicationContextRunner context(RecoveryCoordinator delegate) {
        // Explicit isolated test settings. The application itself has no enablement profile.
        return new ApplicationContextRunner().withUserConfiguration(ExhaustionRecoveryConfiguration.class)
                .withInitializer(context -> {
                    context.getEnvironment().setActiveProfiles("exhaustion-recovery-test");
                    context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
                })
                .withBean(RecoveryCoordinator.class, () -> delegate)
                .withPropertyValues("order.exhaustion-recovery.enabled=true",
                        "order.exhaustion-recovery.scan-interval=5s", "order.exhaustion-recovery.claim-lease=30s");
    }

    private ExhaustionRecoveryWorker worker(RecoveryCoordinator delegate) {
        return new ExhaustionRecoveryWorker(delegate, INTERVAL, LEASE, LOCK_TIMEOUT, 20, 5);
    }

    private record Fixture(String id, UUID sagaId, Owner owner) {}
    private record Exhausted(Fixture saga, UUID step, Intent commit) {}

    private Exhausted exhausted() {
        String suffix = "worker";
        var f = saga(suffix);
        var owner = f.owner();
        String payment = "PAY-" + suffix;
        String reservation = "RES-" + suffix;
        UUID attempt = UUID.randomUUID();
        UUID capture = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        String key = "capture:" + f.id();
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                    saga_payload,payload_hash,hash_schema_version,issued_generation,status,dispatch_authorized_at,dispatch_generation)
                VALUES (?,?,'CAPTURE',?,?,'{}','{}',?,'canonical-v1',?,'DISPATCH_AUTHORIZED',clock_timestamp(),?)
                """, capture, f.sagaId(), command, key, HASH, owner.generation(), owner.generation());
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency,payment_id,status,debit_evidence,final_at)
                SELECT ?,obligation_id,1,?,?,?,?,'canonical-v1',100,'VND',?,'SUCCEEDED','POSTED',clock_timestamp()
                FROM payment_obligations WHERE order_id=?
                """, attempt, command, capture, key, HASH, payment, f.id());
        jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, capture);
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=?,successful_attempt_id=? WHERE order_id=?",
                attempt, attempt, f.id());
        var captureProof = new Evidence(UUID.randomUUID(), capture, command, attempt, payment, "payment-service",
                "CAPTURE", attempt.toString(), "1", "SUCCEEDED",
                json.createObjectNode().put("paymentId", payment).put("debitEvidence", "POSTED").toString(),
                HASH, HASH, "canonical-v1", null, TOTAL, "VND", Instant.now());
        assertThat(persistence.recordVerifiedEvidence(f.id(), captureProof)).isTrue();
        UUID reserveStep = step(f, "reserve-proof");
        var reserve = sagas.findStep(reserveStep).orElseThrow();
        UUID reserveIntent = jdbc.queryForObject("SELECT intent_id FROM saga_steps WHERE step_id=?", UUID.class, reserveStep);
        assertThat(persistence.recordVerifiedEvidence(f.id(), new Evidence(UUID.randomUUID(), reserveIntent,
                reserve.commandId(), null, reservation, "inventory-service", "RESERVE", reservation, "1", "REJECTED",
                "{}", reserve.payloadHash(), HASH, "canonical-v1", null, null, null, Instant.now()))).isTrue();
        jdbc.update("UPDATE orders SET status=?,reservation_status='REJECTED',reservation_verified=true WHERE order_id=?",
                "EXPIRING", f.id());
        jdbc.update("UPDATE sagas SET status='COMPENSATING',branch=?,forward_dispatch_open=false WHERE saga_id=?",
                "EXPIRY", f.sagaId());
        var refund = compensation.materialize(f.id(), owner.token(), owner.generation()).createdIntent();
        assertThat(refund.operation()).isEqualTo("REFUND");
        UUID stepId = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, refund.id());
        var tick = Duration.ofNanos(1000);
        var config = new OrderRetryPolicyConfig("proof-scan", java.util.Collections.nCopies(4, tick), Duration.ZERO,
                tick, tick, tick, Duration.ofSeconds(5), Duration.ofSeconds(30), tick);
        assertThat(retry.enroll(stepId, owner, config)).isTrue();
        for (int i = 0; i < 5; i++) {
            var send = retry.consume(retry.await(stepId, owner).orElseThrow(), owner).orElseThrow();
            assertThat(retry.complete(stepId, owner, send.attemptId(), Observation.TRANSIENT_RESEND_ELIGIBLE,
                    null, "FIXTURE_TRANSIENT")).isTrue();
        }
        // The old dispatch remains independent of the exact successful exhausted Refund.
        var commit = dispatchedCommit(f);
        String refundId = "REF-" + suffix;
        var proof = new Evidence(UUID.randomUUID(), refund.id(), refund.commandId(), attempt, payment, "payment-service",
                "REFUND", refundId, "1", "SUCCEEDED",
                json.createObjectNode().put("paymentId", payment).put("refundId", refundId).toString(),
                refund.hash(), HASH, "canonical-v1", null, TOTAL, "VND", Instant.now());
        assertThat(persistence.recordVerifiedEvidence(f.id(), proof)).isTrue();
        assertThat(refunds.advance(f.id(), owner.token(), owner.generation(), proof.id())).isTrue();
        assertThat(audits(f)).isZero();
        return new Exhausted(f, stepId, commit);
    }

    private Intent dispatchedCommit(Fixture f) {
        UUID intentId = UUID.randomUUID();
        String reservation = f.id().replace("ORD-", "RES-");
        var intent = new Intent(intentId, "COMMIT", UUID.randomUUID(), "commit:" + intentId,
                json.createObjectNode().put("reservationId", reservation).toString(), HASH, "canonical-v1");
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                    saga_payload,payload_hash,hash_schema_version,issued_generation,status,dispatch_authorized_at,dispatch_generation)
                VALUES (?,?,'COMMIT',?,?,?::jsonb,?::jsonb,?,'canonical-v1',?,'DISPATCH_AUTHORIZED',clock_timestamp(),?)
                """, intent.id(), f.sagaId(), intent.commandId(), intent.key(), intent.payload(), intent.payload(),
                intent.hash(), f.owner().generation(), f.owner().generation());
        return intent;
    }

    private void closeCommit(Exhausted work) {
        var f = work.saga();
        var commit = work.commit();
        String reservation = f.id().replace("ORD-", "RES-");
        Instant at = jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
        var proof = new Evidence(UUID.randomUUID(), commit.id(), commit.commandId(), null, reservation,
                "inventory-service", "COMMIT", reservation, commit.id().toString(), "NO_EFFECT", "{}", commit.hash(),
                HASH, "canonical-v1", null, null, null, at);
        assertThat(persistence.recordClosureEvidence(f.id(), proof, new ClosureJournal("closure-" + commit.id(),
                "closure:inventory-service:COMMIT:" + commit.commandId() + ":" + reservation + ":v1",
                f.owner().generation(), at, null))).isTrue();
        com.example.orderworkflow.order.DownstreamClosureFixture.observe(jdbc, proof.id());
    }

    private long audits(Fixture f) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM saga_audit WHERE saga_id=? AND action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'
                """, Long.class, f.sagaId());
    }

    private Fixture saga(String suffix) {
        String order = "ORD-" + suffix;
        UUID saga = UUID.randomUUID();
        String principal = "principal-" + suffix;
        jdbc.update("INSERT INTO users(principal_id,status) VALUES (?,'LEGACY_PENDING')", principal);
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES (?,?,?,'STORE',100,'VND',?,'corr',clock_timestamp(),clock_timestamp(),
                    clock_timestamp()+interval '5 minutes',?,'VERIFIED','MOCK_ACCOUNT',clock_timestamp(),'consent')
                """, order, principal, principal, "RES-" + suffix, principal);
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,forward_dispatch_open)
                VALUES (?,?,'RUNNING','SUCCESS','RESERVE',true)
                """, saga, order);
        var claim = persistence.initialClaim(order, LEASE).orElseThrow();
        return new Fixture(order, saga, new Owner(claim.token(), claim.generation()));
    }

    private UUID step(Fixture saga, String suffix) {
        UUID intentId = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "RESERVE").put("orderId", saga.id())
                .put("reservationId", saga.id().replace("ORD-", "RES-")).put("intentId", intentId.toString());
        var intent = new Intent(intentId, "RESERVE", UUID.randomUUID(), saga.id() + ":" + suffix,
                CanonicalJson.encode(payload), CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertIntent(saga.id(), saga.owner().token(), saga.owner().generation(), intent)).isTrue();
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intentId);

        return step;
    }


    private Map<String, Object> snapshot(Exhausted work) {
        return jdbc.queryForMap("""
                SELECT to_jsonb(st)::text AS step,
                    (SELECT jsonb_agg(a ORDER BY a.sequence_no)::text FROM saga_attempts a
                        WHERE a.step_id=st.step_id) AS journal,
                    (SELECT jsonb_agg(b ORDER BY b.obligation_id)::text FROM saga_obligations b
                        WHERE b.saga_id=st.saga_id) AS obligations,
                    (SELECT count(*) FROM outbox_events WHERE order_id=?) AS outbox
                FROM saga_steps st WHERE step_id=?
                """, work.saga().id(), work.step());
    }
}
