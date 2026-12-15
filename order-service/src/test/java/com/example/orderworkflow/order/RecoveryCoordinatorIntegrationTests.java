package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.service.RecoveryCoordinator;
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
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void reset() {
        jdbc.execute("DROP TRIGGER IF EXISTS reject_recovery ON saga_steps");
        jdbc.execute("DROP FUNCTION IF EXISTS reject_recovery()");
        jdbc.execute("TRUNCATE order_payment_attempt_requests, saga_audit,saga_obligations,verified_evidence,gate_invocations,"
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
