package com.example.orderworkflow.order;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller;
import com.example.orderworkflow.order.repository.ReleaseCompensationCaller.*;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.InventoryEvidence;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL Order transactions, synthetic transport and owner journal. No live owner effects. */
@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class ReleaseCompensationCallerIntegrationTests {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", DB::getJdbcUrl);
        properties.add("spring.datasource.username", DB::getUsername);
        properties.add("spring.datasource.password", DB::getPassword);
    }

    @Autowired AutowireCapableBeanFactory beans;
    private CompensationContinuationIntegrationTests f;
    private Intent release;
    private UUID step;

    private ReleaseScope seed() throws Exception {
        return seed(false);
    }

    private ReleaseScope seed(boolean failure) throws Exception {
        f = beans.createBean(CompensationContinuationIntegrationTests.class);
        f.pending();
        f.reserve();
        if (failure) {
            f.capture("FAILED");
            f.machine.startCompensation(f.order, f.claim.token(), f.claim.generation(), "PAYMENT_FAILED");
            f.branch = ContinuationBranch.FAILURE;
        } else {
            f.enterExpiry();
        }
        release = f.tick().materialization().createdIntent();
        step = f.jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, release.id());
        return current();
    }

    private ReleaseScope current() {
        return new ReleaseScope(f.order, f.saga, step, release.id(), release.commandId(), release.key(),
                release.hash(), f.branch, new Owner(f.claim.token(), f.claim.generation()));
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void verifiedProofAndOnlyIndependentTicksCanClose(boolean failure) throws Exception {
        var scope = seed(failure);
        var waiter = f.retry.prepareRelease(scope).orElseThrow();
        var send = f.retry.consumeRelease(waiter).orElseThrow();
        assertEquals(f.reservation, send.reservationId());
        assertTrue(send.canonicalPayload().equals(release.payload()));
        assertEquals(f.order, send.correlationId());
        assertEquals("canonical-v1", send.hashVersion());
        assertFalse(f.retry.completeRelease(send, Optional.of(UUID.randomUUID())));
        UUID proof = f.releaseProof(release);
        var wrong = new CommittedReleaseSend(waiter, UUID.randomUUID(), f.reservation,
                send.canonicalPayload(), send.hashVersion(), send.correlationId());
        assertFalse(f.retry.completeRelease(wrong, Optional.of(proof)));
        assertTrue(f.retry.completeRelease(send, Optional.of(proof)));
        assertFalse(f.retry.completeRelease(send, Optional.of(proof)));
        assertTrue(f.outbox().isEmpty());
        assertEquals(Outcome.EVIDENCE_APPLIED_OR_REPLAYED, f.tick(new InventoryEvidence(proof)).outcome());
        assertTrue(f.outbox().isEmpty());
        assertEquals(Outcome.TERMINAL_APPLIED, f.tick().outcome());
        assertEquals(Outcome.WAITING, f.tick().outcome());
        assertEquals(1, f.outbox().size());
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void verifiedCompletionWinsDuringBlockedTransportAndDuplicateWaiterCannotSend(boolean failure)
            throws Exception {
        var scope = seed(failure);
        var entered = new CompletableFuture<CommittedReleaseSend>();
        var respond = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var caller = new ReleaseCompensationCaller(f.retry, send -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(1, calls.incrementAndGet());
            entered.complete(send);
            try {
                assertTrue(respond.await(12, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            return 404;
        });
        var waiter = caller.prepare(scope).orElseThrow();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var original = pool.submit(() -> caller.execute(waiter));
            var committed = entered.get(6, TimeUnit.SECONDS);
            assertEquals(Result.REFUSED, pool.submit(() -> caller.execute(waiter)).get(4, TimeUnit.SECONDS));
            assertEquals(1, f.jdbc.queryForObject("""
                    SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'
                    """, Integer.class, step));
            // Fixture proof, not a live Inventory effect. Complete on another connection before HTTP returns.
            var proof = f.releaseProof(release);
            assertTrue(f.retry.completeRelease(committed, Optional.of(proof)));
            var durable = snapshot();
            respond.countDown();
            assertEquals(Result.RECONCILE, original.get(5, TimeUnit.SECONDS));
            assertTrue(durable.equals(snapshot()), "late response must not overwrite verified completion");
            assertEquals(1, calls.get());
            assertTrue(f.outbox().isEmpty());
            assertEquals(Outcome.EVIDENCE_APPLIED_OR_REPLAYED, f.tick(new InventoryEvidence(proof)).outcome());
            assertTrue(f.outbox().isEmpty());
            assertEquals(Outcome.TERMINAL_APPLIED, f.tick().outcome());
            assertEquals(Outcome.WAITING, f.tick().outcome());
            assertEquals(1, f.outbox().size());
        } finally {
            respond.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    // Full rows with deterministic ordering; never print snapshots, claims, or payloads on failure.
    private java.util.List<String> snapshot() {
        return f.jdbc.queryForList("""
                SELECT row_data FROM (
                    SELECT to_jsonb(x)::text row_data FROM orders x WHERE order_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM sagas x WHERE saga_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM saga_steps x WHERE saga_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM saga_intents x WHERE saga_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM saga_attempts x JOIN saga_steps s USING(step_id) WHERE s.saga_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM verified_evidence x WHERE order_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM saga_obligations x WHERE saga_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM saga_audit x WHERE saga_id=?
                    UNION ALL SELECT to_jsonb(x)::text FROM outbox_events x WHERE order_id=?
                ) rows ORDER BY row_data
                """, String.class, f.order, f.saga, f.saga, f.saga, f.saga, f.order, f.saga, f.saga, f.order);
    }

    @Test
    void exactScopeBeforeEnrollmentAndBeforeSend() throws Exception {
        var s = seed();
        var id = UUID.randomUUID();
        var wrong = java.util.List.of(
                new ReleaseScope("other", f.saga, step, s.intentId(), s.commandId(), s.key(), s.hash(), f.branch, s.owner()),
                new ReleaseScope(f.order, id, step, s.intentId(), s.commandId(), s.key(), s.hash(), f.branch, s.owner()),
                new ReleaseScope(f.order, f.saga, id, s.intentId(), s.commandId(), s.key(), s.hash(), f.branch, s.owner()),
                new ReleaseScope(f.order, f.saga, step, id, s.commandId(), s.key(), s.hash(), f.branch, s.owner()),
                new ReleaseScope(f.order, f.saga, step, s.intentId(), id, s.key(), s.hash(), f.branch, s.owner()),
                new ReleaseScope(f.order, f.saga, step, s.intentId(), s.commandId(), "wrong", s.hash(), f.branch, s.owner()),
                new ReleaseScope(f.order, f.saga, step, s.intentId(), s.commandId(), s.key(), "wrong", f.branch, s.owner()),
                new ReleaseScope(f.order, f.saga, step, s.intentId(), s.commandId(), s.key(), s.hash(),
                        ContinuationBranch.FAILURE, s.owner()),
                new ReleaseScope(f.order, f.saga, step, s.intentId(), s.commandId(), s.key(), s.hash(),
                        f.branch, new Owner(id, s.owner().generation())));
        var pristine = snapshot();
        for (var bad : wrong) assertTrue(f.retry.prepareRelease(bad).isEmpty());
        assertTrue(pristine.equals(snapshot()));
        var w = f.retry.prepareRelease(s).orElseThrow();
        var ready = snapshot();
        for (var bad : wrong) assertTrue(f.retry.consumeRelease(
                new ReleaseWaiter(bad, w.revision(), w.nonce(), w.dueAt())).isEmpty());
        assertTrue(f.retry.prepareRelease(s).isEmpty());
        assertTrue(f.retry.consumeRelease(new ReleaseWaiter(s, w.revision()+1, w.nonce(), w.dueAt())).isEmpty());
        assertTrue(f.retry.consumeRelease(new ReleaseWaiter(s, w.revision(), id, w.dueAt())).isEmpty());
        assertTrue(f.retry.consumeRelease(new ReleaseWaiter(s, w.revision(), w.nonce(), w.dueAt().plusSeconds(1))).isEmpty());
        assertTrue(ready.equals(snapshot()));
    }

    @ParameterizedTest
    @ValueSource(strings={"missing","closed","wrong","duplicate","projection","unverified","commit","phase","payload","lease"})
    void stateRacesDenyWithoutWrites(String change) throws Exception {
        var s = seed();
        var w = f.retry.prepareRelease(s).orElseThrow();
        switch (change) {
            case "missing" -> f.jdbc.update("DELETE FROM saga_obligations WHERE saga_id=?", f.saga);
            case "closed" -> f.jdbc.update("UPDATE saga_obligations SET status='CLOSED',closed_at=now() WHERE saga_id=?", f.saga);
            case "wrong" -> f.jdbc.update("UPDATE saga_obligations SET owner_service='payment-service' WHERE saga_id=?", f.saga);
            case "duplicate" -> f.jdbc.update("""
                    INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id)
                    VALUES(gen_random_uuid(),?,?,'INVENTORY_RELEASE','inventory-service','conflicting')
                    """, f.saga, f.order);
            case "projection" -> f.jdbc.update("UPDATE orders SET reservation_status='REJECTED' WHERE order_id=?", f.order);
            case "unverified" -> f.jdbc.update("UPDATE orders SET reservation_verified=false WHERE order_id=?", f.order);
            case "commit" -> f.forwardInventory("COMMIT");
            case "phase" -> f.jdbc.update("""
                    UPDATE saga_steps SET retry_phase='QUERY_EFFECT',next_query_at=next_attempt_at,next_attempt_at=NULL
                    WHERE step_id=?
                    """, step);
            case "payload" -> {
                for (String table : java.util.List.of("saga_intents","saga_steps")) {
                    f.jdbc.update("UPDATE "+table+" SET request_payload=request_payload-'commandId',"
                            +"saga_payload=saga_payload-'commandId' WHERE intent_id=?", release.id());
                }
            }
            case "lease" -> f.jdbc.update("""
                    UPDATE sagas SET claimed_at=now()-interval '60 seconds',lease_until=now()-interval '1 second'
                    WHERE saga_id=?
                    """, f.saga);
        }
        var before = snapshot();
        assertTrue(f.retry.consumeRelease(w).isEmpty());
        assertTrue(before.equals(snapshot()));
    }

    @Test
    void restartAndAbandonedWaiterKeepIdentityAndFenceOldClaim() throws Exception {
        var initial = seed();
        f.takeOverForReleaseFixture();
        assertTrue(f.retry.prepareRelease(initial).isEmpty());
        var abandoned = f.retry.prepareRelease(current()).orElseThrow();
        f.takeOverForReleaseFixture();
        assertTrue(f.retry.prepareRelease(current()).isEmpty());
        assertTrue(f.retry.recover(step, current().owner()));
        var fresh = f.retry.prepareRelease(current()).orElseThrow();
        assertTrue(f.retry.consumeRelease(abandoned).isEmpty());
        var send = f.retry.consumeRelease(fresh).orElseThrow();
        assertEquals(initial.intentId(), send.waiter().scope().intentId());
        assertTrue(f.retry.consumeRelease(fresh).isEmpty());
        f.takeOverForReleaseFixture();
        assertTrue(f.retry.recover(step, current().owner()));
        var after = snapshot();
        assertTrue(f.retry.prepareRelease(current()).isEmpty());
        assertTrue(after.equals(snapshot()));
    }

    @ParameterizedTest
    @ValueSource(strings={"200","202","400","401","403","404","409","500","503","timeout","malformed","disconnect"})
    void ownerObservationNeverConfersProof(String response) throws Exception {
        var s = seed();
        var calls = new AtomicInteger();
        var caller = new ReleaseCompensationCaller(f.retry, send -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(f.jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM saga_attempts a JOIN saga_steps st USING(step_id)
                        JOIN saga_intents i USING(intent_id)
                        WHERE a.attempt_id=? AND st.step_id=? AND st.retry_in_flight=a.attempt_id
                        AND a.kind='SEND' AND a.slot_generation=? AND i.status='DISPATCH_AUTHORIZED'
                        AND i.intent_id=? AND i.command_id=? AND i.idempotency_key=? AND i.payload_hash=?)
                    """, Boolean.class, send.sendAttemptId(), step, s.owner().generation(),
                    s.intentId(), s.commandId(), s.key(), s.hash()));
            calls.incrementAndGet();
            return switch (response) {
                case "timeout" -> throw new java.net.SocketTimeoutException();
                case "malformed" -> throw new IllegalArgumentException();
                case "disconnect" -> throw new IOException();
                default -> Integer.parseInt(response);
            };
        });
        var w = caller.prepare(s).orElseThrow();
        assertEquals(Result.UNKNOWN_RECORDED, caller.execute(w));
        assertEquals(Result.REFUSED, caller.execute(w));
        assertEquals(1, calls.get());
        assertTrue(f.jdbc.queryForObject("""
                SELECT st.retry_phase='QUERY_EFFECT' AND st.attempt_count=1 AND st.query_count=0
                    AND a.outcome='UNKNOWN' AND a.retry_evidence_id IS NULL AND st.retry_in_flight IS NULL
                FROM saga_steps st JOIN saga_attempts a USING(step_id) WHERE st.step_id=?
                """, Boolean.class, step));
        var held = snapshot();
        assertTrue(caller.prepare(s).isEmpty());
        assertTrue(held.equals(snapshot()));
        assertTrue(f.outbox().isEmpty());
    }

    @Test
    void ambientTransactionCannotStartIoAndLateEvidenceRequiresAnIndependentTick() throws Exception {
        var s = seed();
        var calls = new AtomicInteger();
        var caller = new ReleaseCompensationCaller(f.retry, send -> {
            calls.incrementAndGet();
            return 404;
        });
        var waiter = caller.prepare(s).orElseThrow();
        var before = snapshot();
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                beans.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.executeWithoutResult(status -> assertEquals(Result.REFUSED, caller.execute(waiter)));
        assertEquals(0, calls.get());
        assertTrue(before.equals(snapshot()));
        assertEquals(Result.UNKNOWN_RECORDED, caller.execute(waiter));
        assertEquals(1, calls.get());
        UUID proof = f.releaseProof(release);
        assertTrue(caller.prepare(s).isEmpty());
        assertEquals(Outcome.EVIDENCE_APPLIED_OR_REPLAYED, f.tick(new InventoryEvidence(proof)).outcome());
        assertTrue(f.outbox().isEmpty());
        assertEquals(Outcome.TERMINAL_APPLIED, f.tick().outcome());
        assertEquals(1, f.outbox().size());
    }

    @Test
    void takeoverAfterCommitCannotSubstituteNewClaimOrCompleteOldSend() throws Exception {
        var original = seed();
        var snapshot = new java.util.concurrent.atomic.AtomicReference<CommittedReleaseSend>();
        var caller = new ReleaseCompensationCaller(f.retry, send -> {
            f.takeOverForReleaseFixture();
            assertTrue(original.equals(send.waiter().scope()));
            assertFalse(current().owner().equals(original.owner()));
            snapshot.set(send);
            return 200;
        });
        assertEquals(Result.RECONCILE, caller.execute(caller.prepare(original).orElseThrow()));
        UUID proof = f.releaseProof(release);
        var before = snapshot();
        assertFalse(f.retry.completeRelease(snapshot.get(), Optional.of(proof)));
        assertTrue(before.equals(snapshot()));
        assertEquals(Outcome.EVIDENCE_APPLIED_OR_REPLAYED, f.tick(new InventoryEvidence(proof)).outcome());
        assertTrue(f.outbox().isEmpty());
    }

    @Test
    void deferredCommitFailureRollsBackBeforeTransport() throws Exception {
        var s = seed();
        var calls = new AtomicInteger();
        var caller = new ReleaseCompensationCaller(f.retry, send -> calls.incrementAndGet());
        var w = caller.prepare(s).orElseThrow();
        var before = snapshot();
        f.jdbc.execute("""
                CREATE FUNCTION reject_test_send() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'test deferred failure'; END $$;
                CREATE CONSTRAINT TRIGGER reject_test_send AFTER INSERT ON saga_attempts
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_test_send()
                """);
        try {
            var failure = assertThrows(org.springframework.transaction.TransactionException.class, () -> caller.execute(w));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("test deferred failure"));
            assertEquals(0, calls.get());
            assertTrue(before.equals(snapshot()));
        } finally {
            f.jdbc.execute("DROP TRIGGER reject_test_send ON saga_attempts; DROP FUNCTION reject_test_send()");
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"missing","closed","duplicate","wrong","unresolvedReserve","rejected","capture","commit",
            "manual","hold","unverified","mismatchedPayload","wrongKey","wrongHash"})
    void unsafeStateCannotEvenEnroll(String reason) throws Exception {
        var s = seed();
        switch (reason) {
            case "missing" -> f.jdbc.update("DELETE FROM saga_obligations WHERE saga_id=?", f.saga);
            case "closed" -> f.jdbc.update("UPDATE saga_obligations SET status='CLOSED',closed_at=now() WHERE saga_id=?", f.saga);
            case "wrong" -> f.jdbc.update("UPDATE saga_obligations SET related_entity_id='other' WHERE saga_id=?", f.saga);
            case "duplicate" -> f.jdbc.update("""
                    INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id)
                    VALUES(gen_random_uuid(),?,?,'INVENTORY_RELEASE','inventory-service','other')
                    """, f.saga, f.order);
            case "capture" -> f.jdbc.update("UPDATE orders SET capture_status='UNKNOWN' WHERE order_id=?", f.order);
            case "manual" -> f.jdbc.update("UPDATE orders SET refund_status='FAILED' WHERE order_id=?", f.order);
            case "hold" -> f.jdbc.update("UPDATE sagas SET status='COMPENSATION_FAILED' WHERE saga_id=?", f.saga);
            case "unverified" -> f.jdbc.update("UPDATE orders SET reservation_verified=false WHERE order_id=?", f.order);
            case "unresolvedReserve" -> f.jdbc.update("DELETE FROM verified_evidence WHERE order_id=?", f.order);
            case "rejected" -> f.jdbc.update("UPDATE verified_evidence SET status='REJECTED' WHERE order_id=?", f.order);
            case "commit" -> f.forwardInventory("COMMIT");
            case "mismatchedPayload" -> f.jdbc.update("""
                    UPDATE saga_steps SET request_payload=request_payload || '{"extra":true}'::jsonb WHERE step_id=?
                    """, step);
            case "wrongHash","wrongKey" -> {
                String key = reason.equals("wrongKey") ? s.key()+"-other" : s.key();
                String hash = reason.equals("wrongHash") ? "a".repeat(64) : s.hash();
                // Recreate only the untouched step so the composite intent FK remains valid throughout.
                var pristine = f.jdbc.queryForObject("SELECT to_jsonb(st)::text FROM saga_steps st WHERE step_id=?",
                        String.class, step);
                f.jdbc.update("DELETE FROM saga_steps WHERE step_id=? AND retry_revision IS NULL", step);
                f.jdbc.update("UPDATE saga_intents SET idempotency_key=?,payload_hash=? WHERE intent_id=?",
                        key, hash, release.id());
                f.jdbc.update("""
                        INSERT INTO saga_steps SELECT * FROM jsonb_populate_record(NULL::saga_steps,
                           ?::jsonb || jsonb_build_object('idempotency_key',?::text,'payload_hash',?::text))
                        """, pristine, key, hash);
                s = new ReleaseScope(f.order, f.saga, step, s.intentId(), s.commandId(), key, hash, f.branch, s.owner());
            }
        }
        var before = snapshot();
        assertTrue(f.retry.prepareRelease(s).isEmpty());
        assertTrue(before.equals(snapshot()));
    }

    @ParameterizedTest
    @ValueSource(strings={"source_service","command_id","command_payload_hash","resource_id","entity_id","intent_id"})
    void inconsistentStoredEvidenceCannotFinish(String field) throws Exception {
        var s = seed();
        var send = f.retry.consumeRelease(f.retry.prepareRelease(s).orElseThrow()).orElseThrow();
        var proof = f.releaseProof(release);
        String expression = switch (field) {
            case "intent_id" -> "(SELECT intent_id FROM saga_intents WHERE saga_id='"+f.saga+"' AND operation='RESERVE')";
            case "command_id" -> "gen_random_uuid()";
            case "command_payload_hash" -> "repeat('0',64)";
            case "source_service" -> "'payment-service'";
            default -> "'other'";
        };
        f.jdbc.update("UPDATE verified_evidence SET "+field+"="+expression+" WHERE evidence_id=?", proof);
        var before = snapshot();
        assertFalse(f.retry.completeRelease(send, Optional.of(proof)));
        assertTrue(before.equals(snapshot()));
    }
}
