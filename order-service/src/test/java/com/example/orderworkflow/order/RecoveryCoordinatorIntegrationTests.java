package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCandidate;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import com.example.orderworkflow.order.repository.DurableRetryRepository.StoppedExecution;
import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.ClosureJournal;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.example.orderworkflow.order.service.RefundEvidenceProgress;
import com.example.orderworkflow.order.service.RecoveryCoordinator;
import com.example.orderworkflow.order.service.RecoveryCoordinator.ExhaustionDisposition;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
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
@SpringBootTest(properties = {"spring.flyway.enabled=true", "management.health.rabbit.enabled=false"})
class RecoveryCoordinatorIntegrationTests {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Instant START = Instant.parse("2026-12-15T00:00:00Z");
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl()
                + "&currentSchema=public,recovery_test_clock,pg_catalog&prepareThreshold=0");
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired SagaRepository sagas;
    @Autowired DurableRetryRepository retry;
    @Autowired RecoveryCoordinator coordinator;
    @Autowired OrderStateRepository orders;
    @Autowired CompensationIntentCoordinator compensation;
    @Autowired RefundEvidenceProgress refunds;
    @Autowired OrderStateMachine machine;
    @Autowired PlatformTransactionManager transactions;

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
    void raceForOneExpiredClaimAndReuseItForAllStepsAcrossPages() throws Exception {
        var saga = saga("1");
        UUID first = step(saga, "one", true);
        UUID second = step(saga, "two", true);
        var live = saga("2");
        step(live, "live", true);
        clock(START.plusSeconds(30));
        assertThat(persistence.renewLease(live.id(), live.owner().token(), live.owner().generation(), LEASE)).isEmpty();
        // Keep a foreign live Saga in front of a later eligible one.
        extendLease(live, 60);
        var later = saga("3");
        step(later, "later", true);
        clock(START.plusSeconds(60));
        extendLease(live, 90);

        var candidate = retry.scanRecovery(null, 10).get(0);
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        Owner winner;
        try {
            var call = (java.util.concurrent.Callable<DurableRetryRepository.RecoveryResult>) () -> {
                ready.countDown();
                if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Race did not start");
                return retry.recoverCandidate(candidate, null, null, LEASE);
            };
            var left = pool.submit(call);
            var right = pool.submit(call);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            var results = List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
            assertThat(results).filteredOn(row -> row.disposition() == RecoveryDisposition.RECOVERED).hasSize(1);
            winner = results.stream().map(DurableRetryRepository.RecoveryResult::acquiredOwner)
                    .filter(java.util.Objects::nonNull).findFirst().orElseThrow();
        } finally {
            pool.shutdownNow();
        }

        assertThat(winner.generation()).isEqualTo(saga.owner().generation() + 1);
        var page = coordinator.runPage(null, 3, 1, LEASE, Map.of(saga.sagaId(), winner), Map.of());
        assertThat(page.next()).isNotNull();
        var next = coordinator.runPage(page.next(), 3, 1, LEASE, Map.of(saga.sagaId(), winner), Map.of());
        assertThat(next.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition).containsExactly(
                RecoveryDisposition.RECOVERED, RecoveryDisposition.OWNERSHIP_REQUIRED, RecoveryDisposition.RECOVERED);
        assertThat(next.acquiredClaims()).containsOnlyKeys(later.sagaId());
        assertThat(next.next()).isNull();
        assertThat(revision(first)).isEqualTo(2);
        assertThat(revision(second)).isEqualTo(2);
        assertThat(snapshotClaim(saga)).containsEntry("claim_token", winner.token())
                .containsEntry("generation", winner.generation());
        assertThat(sagas.findAttempts(first)).isEmpty();
        assertThat(sagas.findAttempts(second)).isEmpty();
    }

    @Test
    void protectsLiveWaiterAndRejectsAmbientTransaction() {
        var saga = saga("1");
        UUID step = step(saga, "reserve", true);
        var waiter = retry.await(step, saga.owner()).orElseThrow();
        var candidate = candidate(step);
        assertThat(retry.recoverCandidate(candidate, null, null, LEASE).disposition())
                .isEqualTo(RecoveryDisposition.OWNERSHIP_REQUIRED);
        assertThat(retry.recoverCandidate(candidate, saga.owner(), null, LEASE).disposition())
                .isEqualTo(RecoveryDisposition.LIVE_WAITER);
        var wrong = new DurableRetryRepository.Awaited(step, waiter.revision(), UUID.randomUUID(), waiter.dueAt());
        assertThat(retry.recoverCandidate(candidate, saga.owner(), new StoppedExecution(wrong), LEASE).disposition())
                .isEqualTo(RecoveryDisposition.LIVE_WAITER);
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status ->
                coordinator.runPage(null, 4, 1, LEASE, Map.of(), Map.of())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(revision(step)).isOne();
        assertThat(retry.recoverCandidate(candidate, saga.owner(), new StoppedExecution(waiter), LEASE).disposition())
                .isEqualTo(RecoveryDisposition.RECOVERED);
        assertThat(retry.consume(waiter, saga.owner())).isEmpty();
        assertThat(revision(step)).isEqualTo(2);
    }

    @Test
    void successorRecoversInFlightAsUnknownWithoutRewritingCountersOrIdentity() {
        var saga = saga("1");
        UUID step = step(saga, "reserve", true);
        var send = retry.consume(retry.await(step, saga.owner()).orElseThrow(), saga.owner()).orElseThrow();
        var identity = jdbc.queryForMap("SELECT command_id,idempotency_key,payload_hash FROM saga_intents WHERE intent_id=?",
                send.intentId());
        assertThat(retry.recoverCandidate(candidate(step), saga.owner(), null, LEASE).disposition())
                .isEqualTo(RecoveryDisposition.CURRENT_IN_FLIGHT);
        assertThat(sagas.findAttempts(step)).singleElement().satisfies(attempt -> assertThat(attempt.finishedAt()).isNull());

        clock(START.plusSeconds(30));
        var result = retry.recoverCandidate(candidate(step), null, null, LEASE);
        assertThat(result.disposition()).isEqualTo(RecoveryDisposition.RECOVERED);
        assertThat(retry.complete(step, saga.owner(), send.attemptId(),
                Observation.UNKNOWN, null, null)).isFalse();
        assertThat(sagas.findAttempts(step)).singleElement().satisfies(attempt -> {
            assertThat(attempt.outcome()).isEqualTo("UNKNOWN");
            assertThat(attempt.errorCode()).isEqualTo("DISPATCH_OUTCOME_UNKNOWN");
        });
        assertThat(jdbc.queryForMap("""
                SELECT attempt_count,query_count,background_query_count,retry_phase,retry_in_flight
                FROM saga_steps WHERE step_id=?
                """, step)).containsEntry("attempt_count", 1).containsEntry("query_count", 0)
                .containsEntry("background_query_count", 0).containsEntry("retry_phase", "QUERY_EFFECT")
                .containsEntry("retry_in_flight", null);
        assertThat(jdbc.queryForMap("SELECT command_id,idempotency_key,payload_hash FROM saga_intents WHERE intent_id=?",
                send.intentId())).isEqualTo(identity);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5, 6})
    void restartReusesPaymentAnchorAndSkipsOnlyOverdueSlots(int elapsed) {
        var saga = saga("1");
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
        var stopped = retry.await(step, saga.owner()).orElseThrow();
        clock(START.plusSeconds(elapsed));
        var page = coordinator.runPage(null, 2, 1, LEASE,
                Map.of(saga.sagaId(), saga.owner()), Map.of(step, new StoppedExecution(stopped)));
        assertThat(page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                .containsExactly(RecoveryDisposition.RECOVERED);
        assertThat(jdbc.queryForMap("""
                SELECT unknown_since,next_query_at,attempt_count,query_count,retry_waiter FROM saga_steps WHERE step_id=?
                """, step)).containsEntry("unknown_since", Timestamp.from(START))
                .containsEntry("next_query_at", Timestamp.from(START.plusSeconds(elapsed <= 5 ? 5 : 10)))
                .containsEntry("attempt_count", 1).containsEntry("query_count", 0)
                .containsEntry("retry_waiter", null);
        assertThat(sagas.findAttempts(step)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision", "branch", "evidence", "ttl", "terminal", "unclaimed"})
    void staleOrDeferredCandidateCannotAcquireLease(String change) {
        var saga = saga("1");
        UUID step = step(saga, "reserve", true);
        clock(START.plusSeconds(30));
        var candidate = candidate(step);
        var expected = switch (change) {
            case "revision" -> {
                jdbc.update("UPDATE saga_steps SET retry_revision=2 WHERE step_id=?", step);
                yield RecoveryDisposition.CANDIDATE_CHANGED;
            }
            case "branch" -> {
                jdbc.update("UPDATE sagas SET branch='EXPIRY' WHERE saga_id=?", saga.sagaId());
                yield RecoveryDisposition.CANDIDATE_CHANGED;
            }
            case "evidence" -> {
                var stored = sagas.findStep(step).orElseThrow();
                assertThat(persistence.recordVerifiedEvidence(saga.id(), new SagaPersistenceRepository.Evidence(
                        UUID.randomUUID(), candidate.intentId(), stored.commandId(), null, "RES-1",
                        "inventory-service", "RESERVE", "RES-1", "1", "RESERVED", "{}",
                        stored.payloadHash(), "b".repeat(64), "canonical-v1", null, null, null, START))).isTrue();
                yield RecoveryDisposition.FINAL_EVIDENCE;
            }
            case "ttl" -> {
                jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", saga.id());
                yield RecoveryDisposition.OUTSIDE_RECOVERY_SCOPE;
            }
            case "terminal" -> {
                jdbc.update("UPDATE orders SET status='FAILED',failed_at=clock_timestamp(),terminal_at=clock_timestamp() WHERE order_id=?", saga.id());
                yield RecoveryDisposition.OUTSIDE_RECOVERY_SCOPE;
            }
            case "unclaimed" -> {
                jdbc.update("UPDATE sagas SET claim_token=NULL,claimed_at=NULL,lease_until=NULL WHERE saga_id=?",
                        saga.sagaId());
                yield RecoveryDisposition.UNCLAIMED;
            }
            default -> throw new AssertionError(change);
        };
        var before = snapshotClaim(saga);
        long revision = revision(step);
        assertThat(retry.recoverCandidate(candidate, null, null, LEASE).disposition()).isEqualTo(expected);
        assertThat(snapshotClaim(saga)).isEqualTo(before);
        assertThat(revision(step)).isEqualTo(revision);
        assertThat(sagas.findAttempts(step)).isEmpty();
    }

    @Test
    void atomicTakeoverRollsBackWhenRecoveryFails() {
        var saga = saga("1");
        UUID step = step(saga, "reserve", true);
        clock(START.plusSeconds(30));
        var before = snapshotClaim(saga);
        var candidate = candidate(step);
        var later = saga("2");
        UUID laterStep = step(later, "later", true);
        clock(START.plusSeconds(60));
        assertThat(retry.recoverCandidate(candidate, new Owner(UUID.randomUUID(), saga.owner().generation()),
                null, LEASE).disposition()).isEqualTo(RecoveryDisposition.OWNERSHIP_REQUIRED);
        jdbc.execute("""
                CREATE FUNCTION public.reject_recovery() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'recovery write rejected'; END $$
                """);
        jdbc.execute("CREATE TRIGGER reject_recovery BEFORE UPDATE ON saga_steps "
                + "FOR EACH ROW WHEN (OLD.saga_id='" + saga.sagaId() + "') "
                + "EXECUTE FUNCTION public.reject_recovery()");
        assertThatThrownBy(() -> retry.recoverCandidate(candidate, null, null, LEASE))
                .hasMessageContaining("recovery write rejected");
        assertThat(snapshotClaim(saga)).isEqualTo(before);
        assertThat(revision(step)).isOne();
        assertThat(sagas.findAttempts(step)).isEmpty();
        var page = coordinator.runPage(null, 2, 1, LEASE, Map.of(), Map.of());
        assertThat(page.outcomes()).extracting(RecoveryCoordinator.Outcome::disposition)
                .containsExactly(RecoveryDisposition.DATABASE_REJECTED, RecoveryDisposition.RECOVERED);
        assertThat(page.acquiredClaims()).containsOnlyKeys(later.sagaId());
        assertThat(snapshotClaim(saga)).isEqualTo(before);
        assertThat(revision(laterStep)).isEqualTo(2);
    }

    @Test
    void alreadyDispatchedB4StepNeverBecomesARecoveryCandidate() {
        var saga = saga("1");
        UUID step = step(saga, "reserve", false);
        sagas.insertFirstForwardSend(step, saga.owner().token(), saga.owner().generation());
        clock(START.plusSeconds(30));
        assertThat(coordinator.runPage(null, 2, 1, LEASE, Map.of(), Map.of()).outcomes()).isEmpty();
        assertThat(sagas.findAttempts(step)).hasSize(1);
        assertThat(snapshotClaim(saga)).containsEntry("claim_token", saga.owner().token());
    }

    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(1);
    private static final String HASH = "a".repeat(64);
    private static final BigDecimal TOTAL = new BigDecimal("100.00");

    private record Exhausted(Fixture saga, UUID step, UUID proof, Intent commit) {}

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void proofPageRestoresAfterCommittedClosureWithoutChangingRetryHistory(boolean failure) {
        var work = exhausted("1", failure);
        var f = work.saga();
        var held = snapshotClaim(f);
        assertThat(page(Map.of(f.sagaId(), f.owner())).outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED);
        assertThat(snapshotClaim(f)).isEqualTo(held);
        closeCommit(work, work.commit());
        assertThat(retry.scanRecovery(null, 10)).isEmpty();
        var business = businessSnapshot(f);

        var recovered = page(Map.of(f.sagaId(), f.owner()));
        assertThat(recovered.outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.RESTORED);
        assertThat(recovered.acquiredClaims()).isEmpty();
        assertThat(businessSnapshot(f)).isEqualTo(business);
        assertThat(jdbc.queryForMap("SELECT status FROM orders WHERE order_id=?", f.id()))
                .containsEntry("status", failure ? "COMPENSATING" : "EXPIRING");
        assertThat(audits(f)).isOne();
        var restored = snapshotClaim(f);
        assertThat(page(Map.of()).outcomes()).isEmpty();
        assertThat(orders.reevaluateExhaustedCompensation(f.id(), f.owner().token(), f.owner().generation(),
                work.proof(), LOCK_TIMEOUT)).isFalse();
        assertThat(snapshotClaim(f)).isEqualTo(restored);
        if (!failure) {
            assertThat(machine.expire(f.id(), f.owner().token(), f.owner().generation()))
                    .isEqualTo(OrderStateMachine.Transition.APPLIED);
            var terminal = businessSnapshot(f);
            assertThat(page(Map.of()).outcomes()).isEmpty();
            assertThat(businessSnapshot(f)).isEqualTo(terminal);
            assertThat(audits(f)).isOne();
        }
    }

    @Test
    void restartAfterClosureAndClaimFencesStaleCandidateAndRestoresOnceAcrossTwoCallers() throws Exception {
        var work = exhausted("1", false);
        var f = work.saga();
        closeCommit(work, work.commit());
        var stale = orders.scanExhaustionRecovery(null, 1).get(0);
        assertThat(page(Map.of()).outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED);
        clock(START.plus(LEASE));
        var abandoned = orders.prepareExhaustionRecovery(stale, null, stale.generation(), LEASE, LOCK_TIMEOUT)
                .orElseThrow();
        assertThat(abandoned.generation()).isEqualTo(f.owner().generation() + 1);
        assertThat(orders.prepareExhaustionRecovery(stale, null, stale.generation(), LEASE, LOCK_TIMEOUT)).isEmpty();
        // The claim committed before the simulated process stop. A different caller has no token.
        assertThat(page(Map.of()).outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED);
        clock(START.plus(LEASE.multipliedBy(2)));
        var unchanged = businessSnapshot(f);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<RecoveryCoordinator.ExhaustionPage> sweep = () -> {
                start.await();
                return page(Map.of());
            };
            var first = pool.submit(sweep);
            var second = pool.submit(sweep);
            start.countDown();
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results.stream().flatMap(result -> result.outcomes().stream())
                    .filter(result -> result.disposition() == ExhaustionDisposition.RESTORED)).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(snapshotClaim(f)).containsEntry("generation", f.owner().generation() + 2);
        assertThat(jdbc.queryForObject("SELECT retry_generation FROM saga_steps WHERE step_id=?", Long.class, work.step()))
                .isEqualTo(f.owner().generation());
        assertThat(orders.reevaluateExhaustedCompensation(f.id(), abandoned.token(), abandoned.generation(),
                work.proof(), LOCK_TIMEOUT)).isFalse();
        assertThat(audits(f)).isOne();
        assertThat(businessSnapshot(f)).isEqualTo(unchanged);
    }

    @Test
    void boundedCursorPassesBlockedAndForeignRowsAndPreservesOrdinaryLane() {
        var blocked = exhausted("1", false);
        var foreign = exhausted("2", false);
        var ready = exhausted("3", false);
        closeCommit(foreign, foreign.commit());
        var secondHold = dispatchedCommit(ready.saga());
        closeCommit(ready, ready.commit());
        var ordinary = saga("4");
        UUID ordinaryStep = step(ordinary, "ordinary", true);
        clock(START.plus(LEASE).plusSeconds(1));
        extendLease(foreign.saga(), 60);
        var blockedClaim = snapshotClaim(blocked.saga());
        var foreignClaim = snapshotClaim(foreign.saga());
        var readyClaim = snapshotClaim(ready.saga());

        assertThatThrownBy(() -> coordinator.runExhaustionPage(null, 100, 1, LEASE, LOCK_TIMEOUT, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        var first = coordinator.runExhaustionPage(null, 2, 1, LEASE, LOCK_TIMEOUT, Map.of());
        assertThat(first.outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED, ExhaustionDisposition.SKIPPED);
        assertThat(first.next()).isEqualTo(first.outcomes().get(1).candidate().cursor());
        var second = coordinator.runExhaustionPage(first.next(), 2, 1, LEASE, LOCK_TIMEOUT, Map.of());
        assertThat(second.outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED);
        assertThat(second.next()).isNull();
        assertThat(snapshotClaim(blocked.saga())).isEqualTo(blockedClaim);
        assertThat(snapshotClaim(foreign.saga())).isEqualTo(foreignClaim);
        assertThat(snapshotClaim(ready.saga())).isEqualTo(readyClaim);
        closeCommit(ready, secondHold);
        assertThat(page(Map.of()).outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED, ExhaustionDisposition.SKIPPED, ExhaustionDisposition.RESTORED);
        assertThat(coordinator.runPage(null, 2, 1, LEASE, Map.of(), Map.of()).outcomes())
                .singleElement().satisfies(result -> {
                    assertThat(result.candidate().cursor().stepId()).isEqualTo(ordinaryStep);
                    assertThat(result.disposition()).isEqualTo(RecoveryDisposition.RECOVERED);
                });
    }

    @Test
    void perSagaCursorAdvancesPastConflictingProofRowsWithoutClaimChurn() {
        var blocked = exhausted("1", false);
        var ready = exhausted("2", false);
        closeCommit(ready, ready.commit());
        // Two successful observations for the same exhausted command are a deliberately conflicting fixture.
        jdbc.update("""
                INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,resource_id,
                    evidence_version,intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,
                    command_id,command_payload_hash,evidence_hash,amount,currency,observed_at,received_at)
                SELECT gen_random_uuid(),order_id,source_service,operation,entity_id,resource_id,
                    'extra-proof',intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,
                    command_id,command_payload_hash,evidence_hash,amount,currency,observed_at,received_at
                FROM verified_evidence WHERE evidence_id=?
                """, blocked.proof());
        clock(START.plus(LEASE));
        var prior = snapshotClaim(blocked.saga());
        var first = coordinator.runExhaustionPage(null, 4, 1, LEASE, LOCK_TIMEOUT, Map.of());
        assertThat(first.outcomes()).hasSize(1);
        assertThat(first.next()).isNotNull();
        var second = coordinator.runExhaustionPage(first.next(), 4, 1, LEASE, LOCK_TIMEOUT, Map.of());
        assertThat(second.outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.SKIPPED, ExhaustionDisposition.RESTORED);
        assertThat(second.next()).isNull();
        assertThat(snapshotClaim(blocked.saga())).isEqualTo(prior);
    }

    @Test
    void auditFailureRollsBackRestorationAndKeepsCommittedProofAndClaim() {
        var work = exhausted("1", true);
        var f = work.saga();
        closeCommit(work, work.commit());
        clock(START.plus(LEASE));
        var business = businessSnapshot(f);
        jdbc.execute("""
                ALTER TABLE saga_audit ADD CONSTRAINT reject_exhaustion_recovery
                CHECK (action<>'COMPENSATION_RESTORED_AFTER_EXHAUSTION') NOT VALID
                """);
        RecoveryCoordinator.ExhaustionPage result;
        try {
            result = page(Map.of());
            assertThat(result.outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                    .containsExactly(ExhaustionDisposition.DATABASE_REJECTED);
            assertThat(result.acquiredClaims()).containsOnlyKeys(f.sagaId());
            assertThat(audits(f)).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, f.id()))
                    .isEqualTo("COMPENSATION_FAILED");
            assertThat(businessSnapshot(f)).isEqualTo(business);
        } finally {
            jdbc.execute("ALTER TABLE saga_audit DROP CONSTRAINT reject_exhaustion_recovery");
        }
        assertThat(page(result.acquiredClaims()).outcomes()).extracting(RecoveryCoordinator.ExhaustionOutcome::disposition)
                .containsExactly(ExhaustionDisposition.RESTORED);
        assertThat(audits(f)).isOne();
        assertThat(businessSnapshot(f)).isEqualTo(business);
    }

    private RecoveryCoordinator.ExhaustionPage page(Map<UUID, Owner> claims) {
        return coordinator.runExhaustionPage(null, 10, 1, LEASE, LOCK_TIMEOUT, claims);
    }

    private Exhausted exhausted(String suffix, boolean failure) {
        clock(START);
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
                HASH, HASH, "canonical-v1", null, TOTAL, "VND", START);
        assertThat(persistence.recordVerifiedEvidence(f.id(), captureProof)).isTrue();
        UUID reserveStep = step(f, "reserve-proof", false);
        var reserve = sagas.findStep(reserveStep).orElseThrow();
        UUID reserveIntent = jdbc.queryForObject("SELECT intent_id FROM saga_steps WHERE step_id=?", UUID.class, reserveStep);
        assertThat(persistence.recordVerifiedEvidence(f.id(), new Evidence(UUID.randomUUID(), reserveIntent,
                reserve.commandId(), null, reservation, "inventory-service", "RESERVE", reservation, "1", "REJECTED",
                "{}", reserve.payloadHash(), HASH, "canonical-v1", null, null, null, START))).isTrue();
        jdbc.update("UPDATE orders SET status=?,reservation_status='REJECTED',reservation_verified=true WHERE order_id=?",
                failure ? "COMPENSATING" : "EXPIRING", f.id());
        jdbc.update("UPDATE sagas SET status='COMPENSATING',branch=?,forward_dispatch_open=false WHERE saga_id=?",
                failure ? "FAILURE" : "EXPIRY", f.sagaId());
        var refund = compensation.materialize(f.id(), owner.token(), owner.generation()).createdIntent();
        assertThat(refund.operation()).isEqualTo("REFUND");
        UUID stepId = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, refund.id());
        var tick = Duration.ofNanos(1000);
        var config = new OrderRetryPolicyConfig("proof-scan", java.util.Collections.nCopies(4, tick), Duration.ZERO,
                tick, tick, tick, Duration.ofSeconds(5), Duration.ofSeconds(30), tick);
        assertThat(retry.enroll(stepId, owner, config)).isTrue();
        for (int i = 0; i < 5; i++) {
            clock(START.plusNanos(i * 1000L));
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
                refund.hash(), HASH, "canonical-v1", null, TOTAL, "VND", START);
        assertThat(persistence.recordVerifiedEvidence(f.id(), proof)).isTrue();
        assertThat(refunds.advance(f.id(), owner.token(), owner.generation(), proof.id())).isTrue();
        assertThat(audits(f)).isZero();
        return new Exhausted(f, stepId, proof.id(), commit);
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

    private void closeCommit(Exhausted work, Intent commit) {
        var f = work.saga();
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

    private List<String> businessSnapshot(Fixture f) {
        return jdbc.queryForList("""
                SELECT to_jsonb(st)::text FROM saga_steps st WHERE saga_id=?
                UNION ALL SELECT to_jsonb(i)::text FROM saga_intents i WHERE saga_id=?
                UNION ALL SELECT to_jsonb(a)::text FROM saga_attempts a JOIN saga_steps USING(step_id) WHERE saga_id=?
                UNION ALL SELECT to_jsonb(b)::text FROM saga_obligations b WHERE saga_id=?
                UNION ALL SELECT to_jsonb(a)::text FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                    WHERE p.order_id=?
                UNION ALL SELECT to_jsonb(e)::text FROM verified_evidence e WHERE order_id=?
                UNION ALL SELECT to_jsonb(o)::text FROM outbox_events o WHERE order_id=? ORDER BY 1
                """, String.class, f.sagaId(), f.sagaId(), f.sagaId(), f.sagaId(), f.id(), f.id(), f.id());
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

    private RecoveryCandidate candidate(UUID step) {
        return retry.scanRecovery(null, 100).stream().filter(candidate -> candidate.cursor().stepId().equals(step))
                .findFirst().orElseThrow();
    }

    private long revision(UUID step) {
        return jdbc.queryForObject("SELECT retry_revision FROM saga_steps WHERE step_id=?", Long.class, step);
    }

    private Map<String, Object> snapshotClaim(Fixture saga) {
        return jdbc.queryForMap("SELECT claim_token,generation,lease_until,version FROM sagas WHERE saga_id=?", saga.sagaId());
    }

    private void extendLease(Fixture saga, long offset) {
        jdbc.update("UPDATE sagas SET lease_until=? WHERE saga_id=?", Timestamp.from(START.plusSeconds(offset)), saga.sagaId());
    }

    private void clock(Instant now) {
        jdbc.update("UPDATE recovery_test_clock.instant SET value=?", Timestamp.from(now));
    }
}
