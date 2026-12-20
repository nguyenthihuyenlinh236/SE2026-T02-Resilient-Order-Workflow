package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;

import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Awaited;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.service.RecoveryCoordinator;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.RefundEvidenceProgress;
import com.example.orderworkflow.order.service.ExhaustionRecoveryWorkerIntegrationTests;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.convert.ConversionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringJUnitConfig(RecoveryProcessRestartIntegrationTests.DatabaseConfiguration.class)
class RecoveryProcessRestartIntegrationTests {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Duration SCAN = Duration.ofSeconds(5);
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired SagaRepository sagas;
    @Autowired DurableRetryRepository retry;
    @Autowired OrderEvidenceIntake evidenceIntake;
    @TempDir Path directory;

    @ParameterizedTest(name = "lease aged {0}s before stopping")
    @ValueSource(ints = {0, 15})
    @Timeout(120)
    void recoversCommittedWaiterAndUncertainSendAcrossJvmRestart(int leaseAgeSeconds) throws Exception {
        jdbc.execute("TRUNCATE orders, users CASCADE");
        Process original = launch("original");
        Process replacement = null;
        try {
            awaitMarker(original, "original-ready", Duration.ofSeconds(35));
            var payment = snapshot("ORD-1", "CAPTURE");
            var inventory = snapshot("ORD-2", "RESERVE");
            var expiredCapture = snapshot("ORD-5", "CAPTURE");
            var expiredAuthority = expiredCaptureSnapshot();
            assertThat(expiredAuthority.authority()).containsEntry("order_status", "PENDING")
                    .containsEntry("branch", "SUCCESS");
            assertThat(expiredCapture.step()).containsEntry("status", "UNKNOWN");
            assertThat(expiredAuthority.attempts()).singleElement().satisfies(attempt ->
                    assertThat(attempt).containsEntry("attempt_id", expiredAuthority.authority().get("current_attempt_id"))
                            .containsEntry("intent_id", expiredCapture.step().get("intent_id"))
                            .containsEntry("final_at", null));
            assertThat(expiredAuthority.journal()).singleElement().satisfies(entry -> {
                assertThat(entry).containsEntry("step_id", expiredCapture.stepId()).containsEntry("kind", "SEND")
                        .containsEntry("outcome", "UNKNOWN").containsEntry("error_code", "TIMEOUT");
                assertThat(entry.get("finished_at")).isNotNull();
            });
            var effects = effectSnapshot();
            assertThat(payment.step()).containsEntry("retry_phase", "PAYMENT_FAST_QUERY");
            Instant anchor = instant(payment.step(), "unknown_since");
            Instant missed = instant(payment.step(), "next_query_at");
            assertThat(missed).isEqualTo(anchor.plusSeconds(5));
            var staleWaiter = new Awaited(payment.stepId(), payment.revision(),
                    id(payment.step(), "retry_waiter"), missed);
            UUID staleAttempt = id(inventory.step(), "retry_in_flight");
            assertThat(sagas.findAttempts(inventory.stepId())).singleElement()
                    .satisfies(attempt -> assertThat(attempt.finishedAt()).isNull());

            var exhausted = snapshot("ORD-worker", "REFUND");
            Instant leaseExpiry = instant(payment.claim(), "lease_until");
            Instant faultAt = leaseExpiry.minus(LEASE).plusSeconds(leaseAgeSeconds);
            while (dbNow().isBefore(faultAt)) {
                Thread.sleep(50);
            }
            Instant stopDb = dbNow();
            assertThat(stopDb).isBefore(leaseExpiry).isBeforeOrEqualTo(instant(inventory.claim(), "lease_until"));
            assertThat(stopDb).isBefore(instant(exhausted.claim(), "lease_until"));
            long stop = System.nanoTime();
            stop(original);
            int originalExit = original.exitValue();
            Instant launchDb = dbNow();
            long start = System.nanoTime();
            replacement = launch("replacement");
            long spawned = System.nanoTime();
            assertThat(replacement.pid()).isNotEqualTo(original.pid());
            assertThat(original.isAlive()).isFalse();

            awaitMarker(replacement, "replacement-main", Duration.ofSeconds(10));
            long mainObserved = System.nanoTime();
            awaitMarker(replacement, "replacement-ready", Duration.ofSeconds(25));
            awaitMarker(replacement, "recovered", Duration.ofSeconds(45));
            long observed = System.nanoTime();
            assertThat(replacement.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(replacement.exitValue()).withFailMessage(() -> readLog("replacement")).isZero();

            // Recovery must leave expired PENDING/UNKNOWN for the dedicated Closure authority.
            var observation = Files.readAllLines(directory.resolve("recovered"));
            Instant observedDb = Instant.parse(observation.get(0));
            assertThat(observedDb).isAfter(instant(expiredAuthority.authority(), "expire_at"))
                    .isAfter(instant(expiredCapture.claim(), "lease_until"));
            assertThat(snapshot("ORD-5", "CAPTURE")).isEqualTo(expiredCapture);
            assertThat(expiredCaptureSnapshot()).isEqualTo(expiredAuthority);
            var proof = observation.get(2).split(" ");
            assertThat(proof).hasSize(5);
            assertThat(proof).containsExactly("ORD-5", expiredAuthority.authority().get("saga_id").toString(),
                    expiredCapture.stepId().toString(), "OUTSIDE_RECOVERY_SCOPE", proof[4]);
            assertThat(Instant.parse(proof[4])).isAfterOrEqualTo(instant(expiredAuthority.authority(), "expire_at"))
                    .isAfterOrEqualTo(instant(expiredCapture.claim(), "lease_until")).isBeforeOrEqualTo(observedDb);
            System.out.println("expired-capture-recovery " + observation.get(2));

            var recoveredPayment = snapshot("ORD-1", "CAPTURE");
            var recoveredInventory = snapshot("ORD-2", "RESERVE");
            assertSuccessor(payment, recoveredPayment);
            assertSuccessor(inventory, recoveredInventory);
            var recoveredExhaustion = snapshot("ORD-worker", "REFUND");
            assertClaimSuccessor(exhausted, recoveredExhaustion);
            assertThat(recoveredExhaustion.identity()).isEqualTo(exhausted.identity());
            assertThat(recoveredExhaustion.step()).isEqualTo(exhausted.step());
            assertThat(recoveredExhaustion.journal()).isEqualTo(exhausted.journal()).hasSize(5);
            assertThat(recoveredExhaustion.counters()).isEqualTo(exhausted.counters());
            assertThat(persistence.renewLease("ORD-worker", exhausted.owner().token(),
                    exhausted.owner().generation(), LEASE)).isEmpty();
            Instant restored = restorationTime();
            assertThat(restored).isNotNull().isAfterOrEqualTo(instant(recoveredExhaustion.claim(), "claimed_at"));
            assertThat(jdbc.queryForObject("SELECT status FROM sagas WHERE order_id='ORD-worker'", String.class))
                    .isEqualTo("COMPENSATING");
            assertThat(recoveredPayment.step()).containsEntry("unknown_since", Timestamp.from(anchor))
                    .containsEntry("retry_phase", "PAYMENT_FAST_QUERY");
            Instant next = instant(recoveredPayment.step(), "next_query_at");
            Instant recoveredAt = instant(recoveredPayment.claim(), "claimed_at");
            assertThat(next).isAfter(missed).isAfterOrEqualTo(recoveredAt);
            assertThat(next.minusSeconds(5)).isBefore(recoveredAt);
            assertThat(Duration.between(anchor, next).toMillis() % SCAN.toMillis()).isZero();
            assertThat(recoveredPayment.journal()).isEqualTo(payment.journal());
            assertThat(sagas.findAttempts(payment.stepId())).singleElement().satisfies(attempt -> {
                assertThat(attempt.outcome()).isEqualTo("UNKNOWN");
                assertThat(attempt.errorCode()).isEqualTo("TIMEOUT");
            });
            assertThat(recoveredInventory.step()).containsEntry("status", "UNKNOWN")
                    .containsEntry("retry_phase", "QUERY_EFFECT")
                    // The first effect query is due at the DB-clock takeover boundary.
                    .containsEntry("next_query_at", recoveredInventory.claim().get("claimed_at"))
                    .containsEntry("next_attempt_at", null);
            assertThat(recoveredInventory.counters()).containsEntry("attempt_count", 1)
                    .containsEntry("query_count", 0).containsEntry("background_query_count", 0);
            assertThat(recoveredInventory.journal()).singleElement()
                    .satisfies(entry -> assertThat(entry).containsEntry("kind", "SEND"));
            assertThat(recoveredInventory.journal()).isEqualTo(inventory.journal());
            var finishedReserve = sagas.findAttempts(inventory.stepId());
            assertThat(finishedReserve).singleElement().satisfies(attempt -> {
                assertThat(attempt.outcome()).isEqualTo("UNKNOWN");
                assertThat(attempt.errorCode()).isEqualTo("DISPATCH_OUTCOME_UNKNOWN");
                assertThat(attempt.finishedAt()).isNotNull();
            });

            assertThat(retry.consume(staleWaiter, payment.owner())).isEmpty();
            assertThat(retry.complete(inventory.stepId(), inventory.owner(), staleAttempt,
                    Observation.UNKNOWN, null, null)).isFalse();
            assertThat(persistence.renewLease("ORD-1", payment.owner().token(), payment.owner().generation(), LEASE))
                    .isEmpty();
            assertThat(snapshot("ORD-1", "CAPTURE")).isEqualTo(recoveredPayment);
            assertThat(snapshot("ORD-2", "RESERVE")).isEqualTo(recoveredInventory);
            assertThat(effectSnapshot()).isEqualTo(effects);

            UUID historical = acceptLateReserveEvidence(inventory);
            assertThat(persistence.renewLease("ORD-2", inventory.owner().token(), inventory.owner().generation(), LEASE))
                    .isEmpty();
            assertThat(retry.complete(inventory.stepId(), inventory.owner(), staleAttempt,
                    Observation.SUCCEEDED, historical, null)).isFalse();
            assertThat(snapshot("ORD-2", "RESERVE")).isEqualTo(recoveredInventory);
            assertThat(effectSnapshot()).containsEntry("evidence", (Long) effects.get("evidence") + 1)
                    .containsEntry("outbox", effects.get("outbox"));

            var ready = Files.readAllLines(directory.resolve("replacement-ready"));
            Instant readyDb = Instant.parse(ready.get(0));
            assertThat(readyDb).isBetween(launchDb, observedDb);
            System.out.printf("restart phase=%ds scan=5s lease=30s originalPid=%d exit=%d"
                            + " replacementPid=%d exit=0 stopDb=%s launchDb=%s readyDb=%s observedDb=%s"
                            + " stopToLaunchMs=%d stopToSpawnMs=%d stopToMainObservedMs=%d"
                            + " launchToReadyMs=%d childMainToReadyMs=%s"
                            + " stopToObservedMs=%d lockSamples=%s%n",
                    leaseAgeSeconds, original.pid(), originalExit, replacement.pid(), stopDb, launchDb,
                    readyDb, observedDb, millis(start - stop), millis(spawned - stop),
                    millis(mainObserved - stop), elapsed(launchDb, readyDb), ready.get(1),
                    millis(observed - stop), observation.get(1));
            timing("Capture", payment, recoveredPayment, stopDb, launchDb, readyDb, recoveredAt, next, observedDb);
            timing("Reserve", inventory, recoveredInventory, stopDb, launchDb, readyDb,
                    finishedReserve.get(0).finishedAt(),
                    instant(recoveredInventory.step(), "next_query_at"), observedDb);
            timing("Exhaustion", exhausted, recoveredExhaustion, stopDb, launchDb, readyDb,
                    restored, restored, observedDb);
            Files.readAllLines(directory.resolve("replacement.log")).stream()
                    .filter(line -> line.startsWith("recovery-page ")).forEach(System.out::println);
            assertThat(millis(observed - stop)).isLessThanOrEqualTo(45_000);
        } finally {
            try {
                if (replacement != null) stop(replacement);
            } finally {
                stop(original);
            }
        }
    }

    private static void timing(String lane, Snapshot before, Snapshot after, Instant stopDb,
            Instant launchDb, Instant readyDb, Instant action, Instant eligibleAt, Instant observedDb) {
        Instant expiry = instant(before.claim(), "lease_until");
        Instant takeover = instant(after.claim(), "claimed_at");
        System.out.printf("recovery-timing lane=%s expiry=%s takeover=%s actionDb=%s eligibleAt=%s"
                        + " residualAtStopMs=%d residualAtReadyMs=%d expiryToTakeoverMs=%d"
                        + " takeoverToActionMs=%d takeoverToEligibleMs=%d startupToActionMs=%d"
                        + " stopToTakeoverMs=%d observedDb=%s restart30Exceeded=%b takeover45Exceeded=%b%n",
                lane, expiry, takeover, action, eligibleAt, elapsed(stopDb, expiry),
                Math.max(0, elapsed(readyDb, expiry)), elapsed(expiry, takeover), elapsed(takeover, action),
                elapsed(takeover, eligibleAt), elapsed(launchDb, action), elapsed(stopDb, takeover), observedDb,
                action.isAfter(launchDb.plusSeconds(30)), takeover.isAfter(stopDb.plusSeconds(45)));
    }

    private static long elapsed(Instant start, Instant end) {
        return Duration.between(start, end).toMillis();
    }

    private Instant restorationTime() {
        var audits = jdbc.queryForList("""
                SELECT happened_at FROM saga_audit WHERE order_id='ORD-worker'
                    AND action='COMPENSATION_RESTORED_AFTER_EXHAUSTION'
                """, Timestamp.class);
        assertThat(audits).hasSizeLessThanOrEqualTo(1);
        return audits.isEmpty() ? null : audits.get(0).toInstant();
    }

    private UUID acceptLateReserveEvidence(Snapshot original) throws Exception {
        String source = "inventory-service";
        String orderId = "ORD-2";
        String resource = "RES-2";
        String command = original.identity().get("command_id").toString();
        String wireId = UUID.randomUUID().toString();
        String observedAt = dbNow().toString();
        var envelope = json.createObjectNode().put("sourceService", source).put("operation", "RESERVE")
                .put("orderId", orderId).put("commandId", command)
                .put("intentId", original.step().get("intent_id").toString())
                .putNull("attemptId").put("resourceId", resource).put("resourceVersion", 1)
                .put("evidenceId", wireId).put("observedAt", observedAt)
                .put("commandPayloadHash", original.identity().get("payload_hash").toString())
                .putNull("amount").putNull("currency").putNull("reasonCode").put("status", "RESERVED");
        envelope.put("evidenceHash", CanonicalJson.sha256(envelope));
        var journal = envelope.deepCopy().put("commandKey", original.identity().get("idempotency_key").toString())
                .putNull("closure").putNull("tombstone");
        journal.putObject("result").put("reservationId", resource).put("orderId", orderId)
                .put("status", "RESERVED").put("reservedAt", observedAt).putNull("reasonCode");
        byte[] wire = json.writeValueAsBytes(envelope);
        byte[] ownerProof = json.writeValueAsBytes(journal);
        String key = "evidence:inventory-service:RESERVE:" + wireId + ":v1";
        assertThat(evidenceIntake.intakeHttp(source, key, command, wire, facts -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return ownerProof;
        }).disposition()).isEqualTo(OrderEvidenceIntake.Disposition.ACCEPTED);
        assertThat(evidenceIntake.intakeHttp(source, key, command, wire, facts -> {
            throw new AssertionError("Exact replay must use the committed receipt");
        }).disposition()).isEqualTo(OrderEvidenceIntake.Disposition.DUPLICATE);
        return jdbc.queryForObject("""
                SELECT evidence_id FROM verified_evidence WHERE order_id=? AND payload->'_envelope'->>'evidenceId'=?
                """, UUID.class, orderId, wireId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactRenewalAndTakeoverArbitrateOnTheDatabaseLease(boolean expired) throws Exception {
        var fixture = saga(expired ? "4" : "3");
        var owner = fixture.owner();
        var claim = persistence.continueWithCurrentClaim(fixture.id(), owner.token(), owner.generation()).orElseThrow();
        var before = claimRow(fixture.id());
        assertThat(persistence.renewLease(fixture.id(), owner.token(), owner.generation() + 1, LEASE)).isEmpty();
        assertThat(persistence.renewLease(fixture.id(), UUID.randomUUID(), owner.generation(), LEASE)).isEmpty();
        assertThat(claimRow(fixture.id())).isEqualTo(before);
        if (expired) {
            jdbc.update("""
                    UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                        lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                    """, fixture.sagaId());
        }

        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var renew = pool.submit(() -> {
                ready.countDown();
                assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                return persistence.renewLease(fixture.id(), owner.token(), owner.generation(), LEASE);
            });
            var takeover = pool.submit(() -> {
                ready.countDown();
                assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                return persistence.takeoverExpiredLease(fixture.id(), owner.generation(), LEASE);
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            Instant start = dbNow();
            go.countDown();
            var renewed = renew.get(10, TimeUnit.SECONDS);
            var successor = takeover.get(10, TimeUnit.SECONDS);
            Instant end = dbNow();
            var row = claimRow(fixture.id());
            assertThat(instant(row, "lease_until")).isBetween(start.plus(LEASE), end.plus(LEASE));
            assertThat(row).containsEntry("version", (Long) before.get("version") + 1);
            if (expired) {
                assertThat(renewed).isEmpty();
                var winner = successor.orElseThrow();
                assertThat(winner.token()).isNotEqualTo(owner.token());
                assertThat(winner.generation()).isEqualTo(owner.generation() + 1);
                assertThat(persistence.renewLease(fixture.id(), owner.token(), owner.generation(), LEASE)).isEmpty();
                assertThat(persistence.renewLease(fixture.id(), winner.token(), owner.generation(), LEASE)).isEmpty();
                assertThat(claimRow(fixture.id())).isEqualTo(row);
            } else {
                var winner = renewed.orElseThrow();
                assertThat(successor).isEmpty();
                assertThat(winner.token()).isEqualTo(owner.token());
                assertThat(winner.generation()).isEqualTo(owner.generation());
                assertThat(winner.leaseUntil()).isAfter(claim.leaseUntil());
                assertThat(row.get("claimed_at")).isEqualTo(before.get("claimed_at"));
            }
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private Map<String, Object> claimRow(String order) {
        return jdbc.queryForMap("SELECT claim_token,generation,claimed_at,lease_until,version FROM sagas WHERE order_id=?",
                order);
    }

    private void assertSuccessor(Snapshot before, Snapshot after) {
        assertClaimSuccessor(before, after);
        assertThat(after.revision()).isEqualTo(before.revision() + 1);
        assertThat(after.step()).containsEntry("retry_generation", after.owner().generation())
                .containsEntry("retry_waiter", null).containsEntry("retry_in_flight", null);
        assertThat(after.counters()).isEqualTo(before.counters());
        assertThat(after.identity()).isEqualTo(before.identity());
    }

    private void assertClaimSuccessor(Snapshot before, Snapshot after) {
        assertThat(after.owner().token()).isNotEqualTo(before.owner().token());
        assertThat(after.owner().generation()).isEqualTo(before.owner().generation() + 1);
        Instant boundary = instant(before.claim(), "lease_until");
        Instant acquired = instant(after.claim(), "claimed_at");
        assertThat(acquired).isAfterOrEqualTo(boundary);
        assertThat(Duration.between(boundary, acquired)).isLessThanOrEqualTo(Duration.ofSeconds(30));
        assertThat(instant(after.claim(), "lease_until")).isEqualTo(acquired.plus(LEASE));
    }

    private Snapshot snapshot(String order, String operation) {
        var claim = jdbc.queryForMap("""
                SELECT claim_token,generation,claimed_at,lease_until FROM sagas WHERE order_id=?
                """, order);
        var step = jdbc.queryForMap("""
                SELECT step_id,intent_id,saga_steps.status,retry_revision,retry_generation,retry_waiter,retry_in_flight,
                    retry_phase,retry_reason,unknown_since,next_attempt_at,next_query_at
                FROM saga_steps JOIN sagas USING(saga_id) WHERE order_id=? AND operation=?
                """,
                order, operation);
        UUID stepId = id(step, "step_id");
        var counters = jdbc.queryForMap("""
                SELECT attempt_count,query_count,fast_query_count,slow_query_count,background_query_count,
                    payment_lookup_count,policy_version,retry_config::text FROM saga_steps WHERE step_id=?
                """, stepId);
        var identity = jdbc.queryForMap("""
                SELECT command_id,idempotency_key,payload_hash,hash_schema_version FROM saga_intents WHERE intent_id=?
                """, id(step, "intent_id"));
        var journal = jdbc.queryForList("""
                SELECT attempt_id,kind,sequence_no,started_at,slot_revision,slot_due_at,slot_generation,
                    slot_phase,slot_reason,retry_evidence_id FROM saga_attempts WHERE step_id=? ORDER BY sequence_no
                """, stepId);
        return new Snapshot(claim, step, counters, identity, journal);
    }

    private record ExpiredCaptureSnapshot(Map<String, Object> authority, List<Map<String, Object>> attempts,
            List<Map<String, Object>> intents, List<Map<String, Object>> journal) {}

    private ExpiredCaptureSnapshot expiredCaptureSnapshot() {
        var authority = jdbc.queryForMap("""
                SELECT o.status AS order_status,o.expire_at,s.branch,s.saga_id,p.current_attempt_id,
                    to_jsonb(o)::text AS order_row, to_jsonb(s)::text AS saga_row,
                    to_jsonb(p)::text AS obligation_row,
                    (SELECT count(*) FROM verified_evidence e WHERE e.order_id=o.order_id) AS evidence_count,
                    (SELECT count(*) FROM outbox_events e WHERE e.aggregate_id=o.order_id) AS outbox_count,
                    (SELECT count(*) FROM order_payment_attempt_requests r WHERE r.order_id=o.order_id) AS request_count
                FROM orders o JOIN sagas s USING(order_id) JOIN payment_obligations p USING(order_id)
                WHERE o.order_id='ORD-5'
                """);
        assertThat(authority).containsEntry("outbox_count", 0L).containsEntry("request_count", 0L);
        var attempts = jdbc.queryForList("""
                SELECT a.* FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                WHERE p.order_id='ORD-5' ORDER BY a.attempt_id
                """);
        var saga = authority.get("saga_id");
        var intents = jdbc.queryForList("SELECT intent_id,to_jsonb(i)::text AS intent_row FROM saga_intents i "
                + "WHERE saga_id=? ORDER BY intent_id", saga);
        assertThat(intents).hasSize(2);
        var journal = jdbc.queryForList("""
                SELECT a.* FROM saga_attempts a JOIN saga_steps st USING(step_id)
                WHERE st.saga_id=? ORDER BY a.attempt_id
                """, saga);
        return new ExpiredCaptureSnapshot(authority, attempts, intents, journal);
    }

    private Map<String, Object> effectSnapshot() {
        return jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM outbox_events) AS outbox,
                    (SELECT count(*) FROM verified_evidence) AS evidence,
                    (SELECT count(*) FROM payment_attempts) AS payment_attempts,
                    (SELECT count(*) FROM order_payment_attempt_requests) AS payment_requests,
                    (SELECT count(*) FROM orders WHERE status <> 'PENDING') AS non_pending
                """);
    }

    private record Snapshot(Map<String, Object> claim, Map<String, Object> step, Map<String, Object> counters,
            Map<String, Object> identity, List<Map<String, Object>> journal) {
        UUID stepId() { return id(step, "step_id"); }
        long revision() { return (Long) step.get("retry_revision"); }
        Owner owner() { return new Owner(id(claim, "claim_token"), (Long) claim.get("generation")); }


    }

    private Process launch(String mode) throws Exception {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Worker.class.getName(), mode, directory.toString());
        builder.environment().put("SPRING_DATASOURCE_URL", POSTGRES.getJdbcUrl());
        builder.environment().put("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
        builder.environment().put("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword());
        return builder.redirectErrorStream(true).redirectOutput(directory.resolve(mode + ".log").toFile()).start();
    }

    private void awaitMarker(Process process, String marker, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!Files.exists(directory.resolve(marker)) && process.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        String mode = marker.equals("original-ready") ? "original" : "replacement";
        assertThat(Files.exists(directory.resolve(marker)))
                .withFailMessage(() -> "Missing " + marker + ": " + readLog(mode)).isTrue();
    }

    private String readLog(String mode) {
        try {
            return Files.readString(directory.resolve(mode + ".log"));
        } catch (java.io.IOException failure) {
            return failure.toString();
        }
    }

    private static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).as("worker PID %s exited", process.pid()).isTrue();
        }
    }

    private static void marker(Path directory, String name, String value) throws Exception {
        Path temporary = Files.writeString(directory.resolve(name + ".tmp"), value);
        Files.move(temporary, directory.resolve(name), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static UUID id(Map<String, Object> row, String column) {
        return (UUID) row.get(column);
    }

    private static Instant instant(Map<String, Object> row, String column) {
        return ((Timestamp) row.get(column)).toInstant();
    }

    private static long millis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    private Instant dbNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({SagaPersistenceRepository.class, OrderStateRepository.class, SagaRepository.class,
            DurableRetryRepository.class, RecoveryCoordinator.class, OrderEvidenceIntake.class,
            CompensationIntentCoordinator.class, RefundEvidenceProgress.class})
    static class DatabaseConfiguration {
        @Bean
        static ConversionService conversionService() {
            return ApplicationConversionService.getSharedInstance();
        }
    }

    public static class Worker {
        public static void main(String[] args) throws Exception {
            long mainStarted = System.nanoTime();
            Path directory = Path.of(args[1]);
            if ("replacement".equals(args[0])) {
                marker(directory, "replacement-main", Long.toString(ProcessHandle.current().pid()));
            }
            var builder = new SpringApplicationBuilder(DatabaseConfiguration.class).web(WebApplicationType.NONE);
            var options = new java.util.ArrayList<>(List.of("--spring.flyway.enabled=false",
                    "--order.forward-runner.enabled=false", "--order.outbox.publisher.enabled=false",
                    "--spring.datasource.hikari.data-source-properties.ApplicationName=recovery-restart-child"));
            if ("replacement".equals(args[0])) {
                String service = RecoveryCoordinator.class.getPackageName() + ".";
                builder.sources(Class.forName(service + "OrdinaryRecoveryConfiguration"),
                        Class.forName(service + "ExhaustionRecoveryConfiguration"), TimingConfiguration.class);
                options.addAll(List.of("--spring.profiles.active=isolated-recovery-authority-test",
                        "--order.ordinary-recovery.enabled=true", "--order.ordinary-recovery.scan-interval=5s",
                        "--order.ordinary-recovery.claim-lease=30s", "--order.exhaustion-recovery.enabled=true",
                        "--order.exhaustion-recovery.scan-interval=5s", "--order.exhaustion-recovery.claim-lease=30s"));
            }
            try (var context = builder.run(options.toArray(String[]::new))) {
                var fixture = new RecoveryProcessRestartIntegrationTests();
                context.getAutowireCapableBeanFactory().autowireBean(fixture);
                if ("original".equals(args[0])) {
                    ExhaustionRecoveryWorkerIntegrationTests.prepareRestartProof(context.getAutowireCapableBeanFactory());
                    fixture.commitOriginalWork();
                    marker(directory, "original-ready", Long.toString(ProcessHandle.current().pid()));
                    Thread.sleep(Duration.ofSeconds(60).toMillis());
                    throw new IllegalStateException("Original worker was never stopped");
                }
                fixture.recoverFromReplacement(directory, mainStarted, context.getBean(ExpiredCaptureProbe.class));
            }
        }
    }

    private void commitOriginalWork() {
        // The short TTL is set at creation. It expires naturally while waiting for takeover.
        paymentWaiter(saga("5", Duration.ofSeconds(15)));
        var payment = saga("1");
        var inventory = saga("2");
        paymentWaiter(payment);
        UUID step = step(inventory, "uncertain", true);
        retry.consume(retry.await(step, inventory.owner()).orElseThrow(), inventory.owner()).orElseThrow();
        assertThat(persistence.renewLease(payment.id(), payment.owner().token(), payment.owner().generation(), LEASE))
                .isPresent();
        assertThat(persistence.renewLease(inventory.id(), inventory.owner().token(), inventory.owner().generation(), LEASE))
                .isPresent();
    }

    private record RecoveryObservation(UUID sagaId, UUID stepId, RecoveryDisposition disposition, Instant databaseTime) {
        String trace() {
            return "ORD-5 " + sagaId + " " + stepId + " " + disposition + " " + databaseTime;
        }
    }

    private static final class ExpiredCaptureProbe {
        private final AtomicReference<RecoveryObservation> observed = new AtomicReference<>();

        void record(RecoveryCoordinator.Page page, JdbcTemplate db) {
            for (var outcome : page.outcomes()) {
                var candidate = outcome.candidate();
                if (!"ORD-5".equals(candidate.orderId())
                        || outcome.disposition() != RecoveryDisposition.OUTSIDE_RECOVERY_SCOPE) continue;
                var cursor = candidate.cursor();
                var time = db.query("""
                        SELECT observed.sampled_at FROM saga_steps st JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
                        CROSS JOIN (SELECT clock_timestamp() AS sampled_at) observed
                        WHERE o.order_id='ORD-5' AND s.saga_id=? AND st.step_id=? AND st.operation='CAPTURE'
                          AND s.generation=? AND o.expire_at<=observed.sampled_at AND s.lease_until<=observed.sampled_at
                        """, (rs, row) -> rs.getTimestamp(1).toInstant(), cursor.sagaId(), cursor.stepId(),
                        candidate.observedGeneration()).stream().findFirst();
                time.ifPresent(at -> observed.compareAndSet(null,
                        new RecoveryObservation(cursor.sagaId(), cursor.stepId(), outcome.disposition(), at)));
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimingConfiguration {
        @Bean
        static ExpiredCaptureProbe expiredCaptureProbe() {
            return new ExpiredCaptureProbe();
        }

        @Bean
        static BeanPostProcessor recoveryTiming(ObjectProvider<JdbcTemplate> jdbc,
                ObjectProvider<ExpiredCaptureProbe> expiredCaptureProbe) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof RecoveryCoordinator)) return bean;
                    var proxy = new ProxyFactory(bean);
                    proxy.setProxyTargetClass(true);
                    proxy.addAdvice((MethodInterceptor) invocation -> {
                        String lane = invocation.getMethod().getName();
                        if (!lane.equals("runPage") && !lane.equals("runExhaustionPage")) {
                            return invocation.proceed();
                        }
                        var db = jdbc.getObject();
                        Instant start = db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
                        try {
                            var page = invocation.proceed();
                            if (page instanceof RecoveryCoordinator.Page ordinary) {
                                expiredCaptureProbe.getObject().record(ordinary, db);
                            }
                            var dispositions = page instanceof RecoveryCoordinator.Page ordinary
                                    ? ordinary.outcomes().stream().map(outcome -> outcome.disposition().name()).toList()
                                    : ((RecoveryCoordinator.ExhaustionPage) page).outcomes().stream()
                                            .map(outcome -> outcome.disposition().name()).toList();
                            System.out.printf("recovery-page lane=%s dispositions=%s%n", lane, dispositions);
                            return page;
                        } finally {
                            Instant end = db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
                            System.out.printf("recovery-page lane=%s startedDb=%s finishedDb=%s durationMs=%d%n",
                                    lane, start, end, elapsed(start, end));
                        }
                    });
                    return proxy.getProxy();
                }
            };
        }
    }

    private void recoverFromReplacement(Path directory, long mainStarted, ExpiredCaptureProbe probe)
            throws Exception {
        Instant readyDb = dbNow();
        marker(directory, "replacement-ready", readyDb + "\n" + millis(System.nanoTime() - mainStarted));
        long deadline = System.nanoTime() + Duration.ofSeconds(42).toNanos();
        int lockSamples = 0;
        while (System.nanoTime() < deadline) {
            if (jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE application_name='recovery-restart-child' AND wait_event_type='Lock')
                    """, Boolean.class)) {
                lockSamples++;
            }
            var observation = probe.observed.get();
            if (observation != null && snapshot("ORD-1", "CAPTURE").owner().generation() == 2
                    && snapshot("ORD-2", "RESERVE").owner().generation() == 2 && restorationTime() != null) {
                marker(directory, "recovered", dbNow() + "\n" + lockSamples + "\n" + observation.trace());
                return;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Recovery or exact ORD-5 expiry disposition was not observed within the polling budget");
    }

    private UUID paymentWaiter(Fixture saga) {
        UUID reserve = step(saga, "proof", false);
        var reserveStep = sagas.findStep(reserve).orElseThrow();
        var reserveIntent = jdbc.queryForObject("SELECT intent_id FROM saga_steps WHERE step_id=?", UUID.class, reserve);
        String reservation = saga.id().replace("ORD-", "RES-");
        assertThat(persistence.recordVerifiedEvidence(saga.id(), new SagaPersistenceRepository.Evidence(
                UUID.randomUUID(), reserveIntent, reserveStep.commandId(), null, reservation, "inventory-service",
                "RESERVE", reservation, "1", "RESERVED", "{}", reserveStep.payloadHash(), "b".repeat(64),
                "canonical-v1", null, null, null, dbNow()))).isTrue();
        UUID obligation = persistence.findCurrentAttempt(saga.id()).orElseThrow().obligationId();
        UUID intentId = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "CAPTURE").put("orderId", saga.id())
                .put("intentId", intentId.toString()).put("attemptId", attempt.toString())
                .put("obligationId", obligation.toString()).put("ownerPrincipalId", saga.principal())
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

    private record Fixture(String id, UUID sagaId, Owner owner, String principal) {}

    private Fixture saga(String suffix) {
        return saga(suffix, Duration.ofMinutes(5));
    }

    private Fixture saga(String suffix, Duration ttl) {
        String order = "ORD-" + suffix;
        UUID saga = new UUID(0, Long.parseLong(suffix));
        String principal = "principal-" + suffix;
        jdbc.update("INSERT INTO users(principal_id,status) VALUES (?,'LEGACY_PENDING')", principal);
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES (?,?,?,'STORE',100,'VND',?,'corr',clock_timestamp(),clock_timestamp(),
                    clock_timestamp()+(? * interval '1 second'),?,'VERIFIED','MOCK_ACCOUNT',clock_timestamp(),'consent')
                """, order, principal, principal, "RES-" + suffix, ttl.toSeconds(), principal);
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,forward_dispatch_open)
                VALUES (?,?,'RUNNING','SUCCESS','RESERVE',true)
                """, saga, order);
        var claim = persistence.initialClaim(order, LEASE).orElseThrow();
        return new Fixture(order, saga, new Owner(claim.token(), claim.generation()), principal);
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

}
