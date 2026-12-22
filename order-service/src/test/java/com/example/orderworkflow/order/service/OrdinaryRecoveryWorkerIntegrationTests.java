package com.example.orderworkflow.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCursor;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.service.RecoveryCoordinator.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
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
class OrdinaryRecoveryWorkerIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final Duration INTERVAL = Duration.ofSeconds(5);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Instant START = Instant.parse("2026-12-15T00:00:00Z");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl()
                + "&currentSchema=public,recovery_test_clock,pg_catalog&prepareThreshold=0");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired RecoveryCoordinator coordinator;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired SagaRepository sagas;
    @Autowired DurableRetryRepository retry;

    @Test
    void disabledContextRegistersNoWorker() {
        var delegate = mock(RecoveryCoordinator.class);
        new ApplicationContextRunner().withUserConfiguration(OrdinaryRecoveryConfiguration.class)
                .withBean(RecoveryCoordinator.class, () -> delegate)
                .run(context -> assertThat(context).doesNotHaveBean(OrdinaryRecoveryWorker.class));
        verifyNoInteractions(delegate);
    }

    @ParameterizedTest
    @ValueSource(strings = {"order.ordinary-recovery.page-size=21",
            "order.ordinary-recovery.page-size=0", "order.ordinary-recovery.scan-interval=1s",
            "order.ordinary-recovery.claim-lease=0s", "order.dispatch.transaction-timeout-seconds=0"})
    void rejectsInvalidEnabledConfiguration(String property) {
        String rejection = property.contains("page-size") || property.contains("timeout")
                ? "Invalid ordinary recovery page size or timeout"
                : "Ordinary recovery requires the approved 5s scan and 30s lease";
        context(mock(RecoveryCoordinator.class)).withPropertyValues(property)
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage(rejection));
    }

    @Test
    void onePagePerTickRetainsCursorOnFailureAndWrapsOnNextTick() {
        var delegate = mock(RecoveryCoordinator.class);
        var next = new RecoveryCursor(UUID.randomUUID(), UUID.randomUUID());
        var inputs = new java.util.ArrayList<RecoveryCursor>();
        when(delegate.runPage(org.mockito.ArgumentMatchers.nullable(RecoveryCursor.class),
                org.mockito.ArgumentMatchers.eq(20), org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.eq(LEASE), org.mockito.ArgumentMatchers.eq(Map.of()),
                org.mockito.ArgumentMatchers.eq(Map.of()))).thenAnswer(call -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    inputs.add(call.getArgument(0));
                    return switch (inputs.size()) {
                        case 1, 4 -> new Page(List.of(), next, Map.of());
                        case 2 -> throw new IllegalStateException("simulated page failure");
                        default -> new Page(List.of(), null, Map.of());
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
    void boundsClaimRetentionAndDropsRejectedOrIrrelevantAuthority() {
        var delegate = mock(RecoveryCoordinator.class);
        UUID firstSaga = UUID.randomUUID();
        UUID nextSaga = UUID.randomUUID();
        var first = new RecoveryCursor(firstSaga, UUID.randomUUID());
        var rejected = new RecoveryCursor(firstSaga, UUID.randomUUID());
        var later = new RecoveryCursor(nextSaga, UUID.randomUUID());
        var moved = new RecoveryCursor(UUID.randomUUID(), UUID.randomUUID());
        var owner = new Owner(UUID.randomUUID(), 7);
        var unrelated = new Owner(UUID.randomUUID(), 9);
        var inputs = new java.util.ArrayList<Map<UUID, Owner>>();
        var rejection = new RecoveryCoordinator.Outcome(new DurableRetryRepository.RecoveryCandidate(
                rejected, "order", UUID.randomUUID(), "SUCCESS", "IN_PROGRESS", 1, 6, 8),
                RecoveryDisposition.OWNERSHIP_REQUIRED);
        when(delegate.runPage(org.mockito.ArgumentMatchers.nullable(RecoveryCursor.class),
                org.mockito.ArgumentMatchers.eq(20), org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.eq(LEASE), org.mockito.ArgumentMatchers.anyMap(),
                org.mockito.ArgumentMatchers.eq(Map.of()))).thenAnswer(call -> {
                    inputs.add(call.getArgument(4));
                    return switch (inputs.size()) {
                        case 1 -> new Page(List.of(), first, Map.of(firstSaga, owner, nextSaga, unrelated));
                        case 2 -> new Page(List.of(rejection), rejected, Map.of());
                        case 3 -> new Page(List.of(), later, Map.of(nextSaga, unrelated));
                        case 4 -> new Page(List.of(), moved, Map.of());
                        default -> new Page(List.of(), null, Map.of());
                    };
                });
        var worker = worker(delegate);
        worker.start();
        try {
            for (int i = 0; i < 5; i++) worker.tick();
            assertThat(inputs).containsExactly(Map.of(), Map.of(firstSaga, owner), Map.of(),
                    Map.of(nextSaga, unrelated), Map.of());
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
        when(delegate.runPage(null, 20, 1, LEASE, Map.of(), Map.of())).thenAnswer(call -> {
            calls.incrementAndGet();
            thread.set(Thread.currentThread());
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new Page(List.of(), null, Map.of());
        });
        context(delegate).run(context -> {
            var worker = context.getBean(OrdinaryRecoveryWorker.class);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            lane.set((java.util.concurrent.ScheduledExecutorService)
                    org.springframework.test.util.ReflectionTestUtils.getField(worker, "scheduler"));
            assertThat(thread.get().getName()).startsWith("order-ordinary-recovery-");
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

    @BeforeEach
    void reset() {
        jdbc.execute("DROP TRIGGER IF EXISTS reject_recovery ON saga_steps");
        jdbc.execute("DROP FUNCTION IF EXISTS reject_recovery()");
        jdbc.execute("TRUNCATE closure_evidence_bindings, closure_gate_bindings, closure_dispatch_sends, closure_dispatch_bindings, order_payment_attempt_requests, saga_audit,saga_obligations,verified_evidence,gate_invocations,"
                + "saga_attempts,saga_steps,saga_intents,payment_attempts,payment_obligations,"
                + "sagas,outbox_events,order_items,order_idempotency,idempotency_records,orders,users,product_catalog");
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS recovery_test_clock");
        jdbc.execute("CREATE TABLE IF NOT EXISTS recovery_test_clock.instant (value timestamptz NOT NULL)");
        jdbc.execute("TRUNCATE recovery_test_clock.instant");
        jdbc.update("INSERT INTO recovery_test_clock.instant VALUES (?)", Timestamp.from(START));
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION recovery_test_clock.clock_timestamp() RETURNS timestamptz
                LANGUAGE sql VOLATILE AS $$ SELECT value FROM recovery_test_clock.instant $$
                """);
    }


    @Test
    void carriesOnlyCommittedOwnerAcrossAdjacentPagesAndProtectsCurrentWork() {
        var f = saga("1");
        for (int i = 0; i < 4; i++) step(f, "step-" + i, true);
        var steps = jdbc.queryForList("SELECT step_id FROM saga_steps WHERE saga_id=? ORDER BY step_id",
                UUID.class, f.sagaId());
        UUID fencedStep = steps.get(0);
        var fencedSend = retry.consume(retry.await(fencedStep, f.owner()).orElseThrow(), f.owner()).orElseThrow();
        clock(START.plus(LEASE));

        var recorder = new PageRecorder(coordinator);
        var worker = worker(recorder.delegate);
        worker.start();
        try {
            worker.tick();
            assertThat(recorder.inputs).containsExactly(Map.of());
            assertThat(recorder.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                    .containsExactly(RecoveryDisposition.RECOVERED);
            Owner winner = recorder.page.acquiredClaims().get(f.sagaId());
            assertThat(winner.generation()).isEqualTo(f.owner().generation() + 1);
            assertThat(winner.token()).isNotEqualTo(f.owner().token());
            assertThat(sagas.findAttempts(fencedStep)).singleElement().satisfies(attempt -> {
                assertThat(attempt.outcome()).isEqualTo("UNKNOWN");
                assertThat(attempt.finishedAt()).isNotNull();
            });
            assertThat(retry.complete(fencedStep, f.owner(), fencedSend.attemptId(),
                    Observation.SUCCEEDED, null, null)).isFalse();

            UUID waiterStep = steps.get(1);
            UUID inFlightStep = steps.get(2);
            assertThat(retry.recover(waiterStep, winner)).isTrue();
            var waiter = retry.await(waiterStep, winner).orElseThrow();
            assertThat(retry.recover(inFlightStep, winner)).isTrue();
            retry.consume(retry.await(inFlightStep, winner).orElseThrow(), winner).orElseThrow();
            var before = history(f);

            worker.tick();
            assertThat(recorder.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                    .containsExactly(RecoveryDisposition.LIVE_WAITER);
            assertThat(jdbc.queryForObject("SELECT retry_waiter FROM saga_steps WHERE step_id=?", UUID.class, waiterStep))
                    .isEqualTo(waiter.nonce());
            worker.tick();
            assertThat(recorder.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                    .containsExactly(RecoveryDisposition.CURRENT_IN_FLIGHT);
            assertThat(history(f)).isEqualTo(before);
            worker.tick();
            assertThat(recorder.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                    .containsExactly(RecoveryDisposition.RECOVERED);
            assertThat(recorder.page.next()).isNull();
            worker.tick();
            assertThat(recorder.inputs).containsExactly(Map.of(), Map.of(f.sagaId(), winner),
                    Map.of(f.sagaId(), winner), Map.of(f.sagaId(), winner), Map.of());
            assertThat(history(f)).isEqualTo(before);
        } finally {
            worker.stop();
        }
    }

    @Test
    void skipsLiveForeignUnclaimedAndVerifiedFinalWorkWithoutMutatingTheirHistory() {
        var live = saga("1");
        var unclaimed = saga("2");
        var finalProof = saga("3");
        var liveStep = step(live, "live", true);
        retry.await(liveStep, live.owner()).orElseThrow();
        step(unclaimed, "unclaimed", true);
        UUID resolved = step(finalProof, "resolved", true);
        var stored = sagas.findStep(resolved).orElseThrow();
        UUID intent = jdbc.queryForObject("SELECT intent_id FROM saga_steps WHERE step_id=?", UUID.class, resolved);
        assertThat(persistence.recordVerifiedEvidence(finalProof.id(), new Evidence(UUID.randomUUID(), intent,
                stored.commandId(), null, "RES-3", "inventory-service", "RESERVE", "RES-3", "1", "RESERVED",
                "{}", stored.payloadHash(), "b".repeat(64), "canonical-v1", null, null, null, START))).isTrue();
        jdbc.update("UPDATE sagas SET claim_token=NULL,claimed_at=NULL,lease_until=NULL WHERE saga_id=?", unclaimed.sagaId());
        jdbc.update("UPDATE sagas SET lease_until=? WHERE saga_id=?", Timestamp.from(START.plusSeconds(60)), live.sagaId());
        clock(START.plus(LEASE));
        var state = List.of(history(live), history(unclaimed), history(finalProof));
        var recorder = new PageRecorder(coordinator);
        var worker = worker(recorder.delegate);
        worker.start();
        try {
            worker.tick();
            assertThat(recorder.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition).containsExactly(
                    RecoveryDisposition.OWNERSHIP_REQUIRED, RecoveryDisposition.UNCLAIMED, RecoveryDisposition.FINAL_EVIDENCE);
            assertThat(recorder.page.acquiredClaims()).isEmpty();
            assertThat(List.of(history(live), history(unclaimed), history(finalProof))).isEqualTo(state);
            assertThat(coordinator.runExhaustionPage(null, 20, 1, LEASE, Duration.ofSeconds(1), Map.of()).outcomes())
                    .isEmpty();
        } finally {
            worker.stop();
        }
    }

    @Test
    void restartStartsFreshAndResumesPaymentAnchorWithoutExecutingMissedSlots() {
        var f = saga("1");
        UUID payment = paymentWaiter(f);
        var initial = history(f);
        var earlier = new PageRecorder(coordinator);
        var first = worker(earlier.delegate);
        first.start();
        try {
            first.tick();
            assertThat(earlier.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                    .containsExactly(RecoveryDisposition.OWNERSHIP_REQUIRED);
        } finally {
            first.stop();
        }
        clock(START.plusSeconds(32));
        var restarted = new PageRecorder(coordinator);
        var worker = worker(restarted.delegate);
        worker.start();
        try {
            worker.tick();
            assertThat(restarted.cursors).containsExactly((RecoveryCursor) null);
            assertThat(restarted.page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                    .containsExactly(RecoveryDisposition.RECOVERED);
            assertThat(jdbc.queryForMap("""
                    SELECT unknown_since,next_query_at,attempt_count,query_count,retry_waiter
                    FROM saga_steps WHERE step_id=?
                    """, payment)).containsEntry("unknown_since", Timestamp.from(START))
                    .containsEntry("next_query_at", Timestamp.from(START.plusSeconds(35)))
                    .containsEntry("attempt_count", 1).containsEntry("query_count", 0)
                    .containsEntry("retry_waiter", null);
            assertThat(history(f)).isEqualTo(initial);
            worker.tick();
            assertThat(history(f)).isEqualTo(initial);
        } finally {
            worker.stop();
        }
    }

    private static final class PageRecorder {
        final RecoveryCoordinator delegate = mock(RecoveryCoordinator.class);
        final List<RecoveryCursor> cursors = new java.util.ArrayList<>();
        final List<Map<UUID, Owner>> inputs = new java.util.ArrayList<>();
        Page page;

        PageRecorder(RecoveryCoordinator coordinator) {
            when(delegate.runPage(org.mockito.ArgumentMatchers.nullable(RecoveryCursor.class),
                    org.mockito.ArgumentMatchers.eq(20), org.mockito.ArgumentMatchers.eq(1),
                    org.mockito.ArgumentMatchers.eq(LEASE), org.mockito.ArgumentMatchers.anyMap(),
                    org.mockito.ArgumentMatchers.eq(Map.of()))).thenAnswer(call -> {
                        RecoveryCursor cursor = call.getArgument(0);
                        Map<UUID, Owner> owners = call.getArgument(4);
                        cursors.add(cursor);
                        inputs.add(owners);
                        page = coordinator.runPage(cursor, 20, 1, LEASE, owners, Map.of());
                        return page;
                    });
        }
    }

    private List<String> history(Fixture f) {
        return jdbc.queryForList("""
                SELECT to_jsonb(i)::text FROM saga_intents i WHERE saga_id=?
                UNION ALL SELECT to_jsonb(a)::text FROM saga_attempts a JOIN saga_steps USING(step_id) WHERE saga_id=?
                UNION ALL SELECT jsonb_build_array(step_id,attempt_count,query_count,background_query_count,
                    payment_lookup_count,retry_config)::text FROM saga_steps WHERE saga_id=?
                UNION ALL SELECT to_jsonb(o)::text FROM outbox_events o WHERE order_id=? ORDER BY 1
                """, String.class, f.sagaId(), f.sagaId(), f.sagaId(), f.id());
    }

    private UUID paymentWaiter(Fixture saga) {
        UUID reserve = step(saga, "proof", false);
        var reserveStep = sagas.findStep(reserve).orElseThrow();
        var reserveIntent = jdbc.queryForObject("SELECT intent_id FROM saga_steps WHERE step_id=?", UUID.class, reserve);
        assertThat(persistence.recordVerifiedEvidence(saga.id(), new SagaPersistenceRepository.Evidence(
                UUID.randomUUID(), reserveIntent, reserveStep.commandId(), null, "RES-1", "inventory-service",
                "RESERVE", "RES-1", "1", "RESERVED", "{}", reserveStep.payloadHash(), "b".repeat(64),
                "canonical-v1", null, null, null, START))).isTrue();
        UUID obligation = persistence.findCurrentAttempt(saga.id()).orElseThrow().obligationId();
        UUID intentId = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "CAPTURE").put("orderId", saga.id())
                .put("intentId", intentId.toString()).put("attemptId", attempt.toString())
                .put("obligationId", obligation.toString()).put("ownerPrincipalId", "principal-1")
                .put("amount", "100.00").put("currency", "VND");
        var intent = new Intent(intentId, "CAPTURE", UUID.randomUUID(), "capture:" + saga.id(),
                CanonicalJson.encode(payload), CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertCaptureAttempt(saga.id(), saga.owner().token(), saga.owner().generation(),
                obligation, null, attempt, intent)).isTrue();
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intentId);
        assertThat(retry.enroll(step, saga.owner(), OrderRetryPolicyConfig.demo())).isTrue();
        var send = retry.consume(retry.await(step, saga.owner()).orElseThrow(), saga.owner()).orElseThrow();
        assertThat(retry.complete(step, saga.owner(), send.attemptId(), Observation.UNKNOWN, null, "TIMEOUT")).isTrue();
        retry.await(step, saga.owner()).orElseThrow();
        return step;
    }

    private record Fixture(String id, UUID sagaId, Owner owner) {}

    private Fixture saga(String suffix) {
        String order = "ORD-" + suffix;
        UUID saga = new UUID(0, Long.parseLong(suffix));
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

    private UUID step(Fixture saga, String suffix, boolean enrolled) {
        UUID intentId = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "RESERVE").put("orderId", saga.id())
                .put("reservationId", saga.id().replace("ORD-", "RES-")).put("intentId", intentId.toString());
        var intent = new Intent(intentId, "RESERVE", UUID.randomUUID(), saga.id() + ":" + suffix,
                CanonicalJson.encode(payload), CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertIntent(saga.id(), saga.owner().token(), saga.owner().generation(), intent)).isTrue();
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intentId);
        if (enrolled) assertThat(retry.enroll(step, saga.owner(), OrderRetryPolicyConfig.demo())).isTrue();
        return step;
    }

    private void clock(Instant now) {
        jdbc.update("UPDATE recovery_test_clock.instant SET value=?", Timestamp.from(now));
    }

    private ApplicationContextRunner context(RecoveryCoordinator delegate) {
        return new ApplicationContextRunner().withUserConfiguration(OrdinaryRecoveryConfiguration.class)
                .withInitializer(context -> {
                    context.getEnvironment().setActiveProfiles("ordinary-recovery-test");
                    context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
                })
                .withBean(RecoveryCoordinator.class, () -> delegate)
                .withPropertyValues("order.ordinary-recovery.enabled=true",
                        "order.ordinary-recovery.scan-interval=5s", "order.ordinary-recovery.claim-lease=30s");
    }

    private OrdinaryRecoveryWorker worker(RecoveryCoordinator delegate) {
        return new OrdinaryRecoveryWorker(delegate, INTERVAL, LEASE, 20, 5);
    }
}
