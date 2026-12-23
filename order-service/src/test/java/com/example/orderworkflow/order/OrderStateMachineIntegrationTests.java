package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.sql.Timestamp;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.example.orderworkflow.order.service.OrderStateMachine;
import com.example.orderworkflow.order.service.TtlCandidateScanner;
import com.example.orderworkflow.order.service.TtlClaimCoordinator;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;
import com.example.orderworkflow.order.service.OrderStateMachine.Transition;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.OrderGateAuthority;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Action;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.OutboxClaim;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.PublishResult;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.RetryPolicy;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.ClosureJournal;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Obligation;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false", "order.gate.lock-timeout=8s"})
class OrderStateMachineIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        // Resolve the optional test clock on every connection, even after the pool warms up.
        p.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl()
                + "&currentSchema=public,durable_test_clock,pg_catalog&prepareThreshold=0");
        p.add("spring.datasource.username", POSTGRES::getUsername);
        p.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OrderStateMachine machine;
    @Autowired TtlCandidateScanner scanner;
    @Autowired TtlClaimCoordinator coordinator;
    @Autowired ApplicationContext application;
    @Autowired SagaRepository sagas;
    @Autowired DurableRetryRepository retry;
    @Autowired OrderGateAuthority gate;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired OutboxPublisherRepository outboxPublisher;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;

    @BeforeEach
    void reset() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_outbox_trigger ON outbox_events");
        jdbc.execute("DROP FUNCTION IF EXISTS fail_outbox_insert()");
        jdbc.execute("DROP TRIGGER IF EXISTS fail_attempt_trigger ON saga_attempts");
        jdbc.execute("DROP FUNCTION IF EXISTS fail_attempt_insert()");
        jdbc.execute("TRUNCATE closure_evidence_bindings, closure_gate_bindings, closure_dispatch_sends, closure_dispatch_bindings, order_payment_attempt_requests, saga_audit,saga_obligations,verified_evidence,gate_invocations,"
                + "saga_attempts,saga_steps,saga_intents,payment_attempts,payment_obligations,"
                + "sagas,outbox_events,order_items,order_idempotency,idempotency_records,orders,users,product_catalog");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claim", "ttl", "evidence", "gate", "retry"})
    void obligationIsLockedBeforeIntentAcrossTwoPostgresSessions(String path) throws Exception {
        String id = order(databaseNow().plusSeconds(300));
        var owner = claim(id);
        var intent = fixtureIntent(id, "RESERVE", "lock-order:" + id);
        var obligation = new Obligation(UUID.randomUUID(), "INVENTORY_RELEASE", "inventory-service", id);
        assertThat(persistence.openObligation(id, owner.token(), owner.generation(), obligation)).isTrue();
        var transaction = new TransactionTemplate(transactions);
        var executor = Executors.newSingleThreadExecutor();
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intent.id());
        try {
            Future<?>[] worker = new Future<?>[1];
            transaction.executeWithoutResult(tx -> {
                jdbc.queryForList("SELECT obligation_id FROM saga_obligations WHERE obligation_id=? FOR UPDATE",
                        obligation.id());
                int blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                worker[0] = executor.submit(() -> {
                    if ("gate".equals(path)) {
                        var request = new OrderGateAuthority.Invocation(UUID.randomUUID(), id, intent.id(),
                                "RESERVE", intent.commandId(), "lock-test", null, intent.hash(), owner.token(),
                                owner.generation(), "inventory-service");
                        assertThat(gate.decide("inventory-service", "gate:" + intent.id() + ":lock-test:v1",
                                "corr", request).decision()).isEqualTo("DENIED");
                        return;
                    }
                    transaction.executeWithoutResult(other -> {
                        jdbc.execute("SET LOCAL lock_timeout='10s'");
                        switch (path) {
                            case "claim" -> assertThat(persistence.continueWithCurrentClaim(id,
                                    owner.token(), owner.generation())).contains(owner);
                            case "ttl" -> assertThat(machine.claimExpired(id, owner.token(), owner.generation())).isNull();
                            case "evidence" -> {
                                other.setRollbackOnly();
                                assertThatThrownBy(() -> persistence.recordVerifiedEvidence(id,
                                    new Evidence(UUID.randomUUID(), intent.id(), intent.commandId(), null, id,
                                            "inventory-service", "RESERVE", id, "1", "NO_EFFECT", "{}",
                                            intent.hash(), intent.hash(), "canonical-v1", null, null, null, databaseNow())))
                                    .isInstanceOf(IllegalArgumentException.class);
                            }
                            case "retry" -> assertThat(retry.enroll(step,
                                    new DurableRetryRepository.Owner(owner.token(), owner.generation()),
                                    OrderRetryPolicyConfig.demo())).isTrue();
                            default -> throw new AssertionError(path);
                        }
                    });
                });
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(4)).until(() ->
                        Boolean.TRUE.equals(jdbc.queryForObject("""
                                SELECT EXISTS(SELECT 1 FROM pg_stat_activity
                                    WHERE datname=current_database() AND ?=ANY(pg_blocking_pids(pid)))
                                """, Boolean.class, blocker)));
                assertThat(jdbc.queryForList("SELECT intent_id FROM saga_intents WHERE intent_id=? FOR UPDATE NOWAIT",
                        intent.id())).hasSize(1);
            });
            worker[0].get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void durableSlotRollsBackThenCommitsOnceAndRecoversUncertainSend() throws Exception {
        String id = order(databaseNow().plusSeconds(300));
        var claim = claim(id);
        var owner = new DurableRetryRepository.Owner(claim.token(), claim.generation());
        var command = fixtureIntent(id, "RELEASE", "r2:" + id,
                json.createObjectNode().put("orderId", id).put("reservationId", reservationId(id)).toString());
        jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?", id);
        jdbc.update("UPDATE sagas SET branch='FAILURE',status='COMPENSATING' WHERE order_id=?", id);
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, command.id());
        assertThat(retry.enroll(step, owner, OrderRetryPolicyConfig.demo())).isTrue();
        var slot = retry.await(step, owner).orElseThrow();
        assertThat(retry.consume(slot, new DurableRetryRepository.Owner(UUID.randomUUID(), owner.generation()))).isEmpty();
        assertThat(retry.consume(slot, new DurableRetryRepository.Owner(owner.token(), owner.generation() + 1))).isEmpty();
        jdbc.execute("CREATE FUNCTION fail_attempt_insert() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN RAISE EXCEPTION 'r2 journal fault'; END $$");
        jdbc.execute("CREATE TRIGGER fail_attempt_trigger BEFORE INSERT ON saga_attempts "
                + "FOR EACH ROW EXECUTE FUNCTION fail_attempt_insert()");
        assertThatThrownBy(() -> retry.consume(slot, owner)).hasMessageContaining("r2 journal fault");
        assertThat(sagas.findAttempts(step)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM saga_steps WHERE step_id=?", Integer.class, step)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM saga_intents WHERE intent_id=?", String.class, command.id()))
                .isEqualTo("AUTHORIZED");
        jdbc.execute("DROP TRIGGER fail_attempt_trigger ON saga_attempts");
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        DurableRetryRepository.Started sent;
        try {
            var first = workers.submit(() -> { start.await(); return retry.consume(slot, owner); });
            var second = workers.submit(() -> { start.await(); return retry.consume(slot, owner); });
            start.countDown();
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
            sent = results.stream().flatMap(Optional::stream).findFirst().orElseThrow();
        } finally {
            workers.shutdownNow();
        }
        assertThat(sent).isEqualTo(new DurableRetryRepository.Started(sent.attemptId(), command.id(),
                command.commandId(), command.key(), command.hash(), Action.SEND));
        assertThat(sagas.findAttempts(step)).hasSize(1);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at,
                    slot_revision,slot_due_at,slot_generation,slot_phase,slot_reason)
                SELECT gen_random_uuid(),step_id,kind,sequence_no+1,started_at,
                    slot_revision,slot_due_at,slot_generation,slot_phase,slot_reason
                FROM saga_attempts WHERE attempt_id=?
                """, sent.attemptId())).hasMessageContaining("saga_attempts_unique_retry_slot");
        assertThat(retry.recover(step, owner)).isFalse();
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, id);
        assertThat(retry.complete(step, owner, sent.attemptId(), Observation.UNKNOWN, null, "TIMEOUT")).isFalse();
        var successor = persistence.takeoverExpiredLease(id, owner.generation(), Duration.ofSeconds(30)).orElseThrow();
        var nextOwner = new DurableRetryRepository.Owner(successor.token(), successor.generation());
        assertThat(retry.recover(step, nextOwner)).isTrue();
        assertThat(retry.consume(slot, nextOwner)).isEmpty();
        var query = retry.consume(retry.await(step, nextOwner).orElseThrow(), nextOwner).orElseThrow();
        assertThat(query.action()).isEqualTo(Action.QUERY_EFFECT);
        assertThat(retry.complete(step, nextOwner, query.attemptId(), Observation.QUERY_TIMEOUT, null, "TIMEOUT")).isTrue();
        assertThat(jdbc.queryForMap("SELECT attempt_count,query_count FROM saga_steps WHERE step_id=?", step))
                .containsEntry("attempt_count", 1).containsEntry("query_count", 1);
    }

    @Test
    void durableFinalResultRequiresMatchingVerifiedEvidenceAndCannotAuthorizeAnotherSend() {
        String id = order(databaseNow().plusSeconds(300));
        var claim = claim(id);
        var owner = new DurableRetryRepository.Owner(claim.token(), claim.generation());
        var command = fixtureIntent(id, "RELEASE", "r2-final:" + id,
                json.createObjectNode().put("orderId", id).put("reservationId", reservationId(id)).toString());
        jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?", id);
        jdbc.update("UPDATE sagas SET branch='FAILURE',status='COMPENSATING' WHERE order_id=?", id);
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, command.id());
        assertThat(retry.enroll(step, owner, OrderRetryPolicyConfig.demo())).isTrue();
        var send = retry.consume(retry.await(step, owner).orElseThrow(), owner).orElseThrow();
        assertThat(retry.complete(step, owner, send.attemptId(), Observation.SUCCEEDED, UUID.randomUUID(), null))
                .isFalse();
        String reservation = reservationId(id);
        var proof = storeEvidence(id, new Evidence(UUID.randomUUID(), command.id(), command.commandId(),
                null, reservation, "inventory-service", "RELEASE", reservation, "1", "RELEASED", "{}",
                command.hash(), "b".repeat(64), "canonical-v1", null, null, null, databaseNow()));
        assertThat(retry.complete(step, owner, send.attemptId(), Observation.SUCCEEDED, proof.id(), null)).isTrue();
        assertThat(retry.await(step, owner)).isEmpty();
        assertThat(retry.recover(step, owner)).isFalse();
        assertThat(jdbc.queryForObject("SELECT retry_evidence_id FROM saga_attempts WHERE attempt_id=?",
                UUID.class, send.attemptId())).isEqualTo(proof.id());
        assertThat(status(id)).isEqualTo("COMPENSATING");
    }

    @Test
    void durableRetryRejectsUnprovenLegacyHistory() {
        String id = order(databaseNow().plusSeconds(300));
        var claim = claim(id);
        var owner = new DurableRetryRepository.Owner(claim.token(), claim.generation());
        UUID step = compensationStep(id, "RELEASE", "IN_PROGRESS", 1, databaseNow());
        assertThat(retry.enroll(step, owner, OrderRetryPolicyConfig.demo())).isFalse();
        assertThat(retry.await(step, owner)).isEmpty();
        assertThat(retry.recover(step, owner)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void durableCaptureLookupRollsBackAndKeepsItsOwnBudget(boolean restart) {
        String id = order(databaseNow().plusSeconds(300));
        String principal = "customer-retry-lookup";
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,status) VALUES (?,?,?,'ACTIVE')
                """, principal, principal, "fixture");
        jdbc.update("""
                UPDATE orders SET owner_principal_id=?,consent_status='VERIFIED',
                    payment_method='MOCK_ACCOUNT',payment_consent_at=clock_timestamp(),
                    payment_consent_reference='CONSENT-1' WHERE order_id=?
                """, principal, id);
        jdbc.update("UPDATE payment_obligations SET owner_principal_id=? WHERE order_id=?", principal, id);
        jdbc.update("UPDATE sagas SET forward_dispatch_open=true WHERE order_id=?", id);
        inventoryEvidence(id, "RESERVE", "RESERVED", reservationId(id), "{}");
        var holder = claim(id);
        var owner = new DurableRetryRepository.Owner(holder.token(), holder.generation());
        UUID obligation = persistence.findCurrentAttempt(id).orElseThrow().obligationId();
        UUID attempt = UUID.randomUUID();
        UUID intentId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "CAPTURE").put("orderId", id)
                .put("intentId", intentId.toString()).put("commandId", commandId.toString())
                .put("attemptId", attempt.toString()).put("obligationId", obligation.toString())
                .put("ownerPrincipalId", principal).put("amount", "100.00").put("currency", "VND");
        var command = new Intent(intentId, "CAPTURE", commandId, "capture:" + id + ":v1",
                CanonicalJson.encode(payload), CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertCaptureAttempt(id, holder.token(), holder.generation(), obligation,
                null, attempt, command)).isTrue();
        UUID step = durableStep(command);
        Instant start = databaseNow();
        withDurableTestClock(start, () -> {
            extendDurableFixtureLease(id, start);
            assertThat(retry.enroll(step, owner, OrderRetryPolicyConfig.demo())).isTrue();
            for (long offset : List.of(0L, 1L, 3L, 7L, 15L)) {
                var send = retry.await(step, owner).orElseThrow();
                assertThat(send.dueAt()).isEqualTo(start.plusSeconds(offset));
                setDurableTestClock(send.dueAt());
                var started = retry.consume(send, owner).orElseThrow();
                assertDurableIdentity(started, command, Action.SEND);
                assertThat(retry.complete(step, owner, started.attemptId(), Observation.TRANSIENT_RESEND_ELIGIBLE,
                        null, "TRANSIENT")).isTrue();
            }

            var lookup = retry.await(step, owner).orElseThrow();
            jdbc.execute("""
                    CREATE FUNCTION public.fail_attempt_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'pre-D04 lookup journal fault'; END $$
                    """);
            jdbc.execute("CREATE TRIGGER fail_attempt_trigger BEFORE INSERT ON saga_attempts "
                    + "FOR EACH ROW EXECUTE FUNCTION public.fail_attempt_insert()");
            assertThatThrownBy(() -> retry.consume(lookup, owner)).hasMessageContaining("pre-D04 lookup journal fault");
            assertPaymentCounts(step, 5, 0, 0, 0, 0);
            assertThat(sagas.findAttempts(step)).hasSize(5).allMatch(row -> row.kind().equals("SEND"));
            assertThat(jdbc.queryForMap("""
                    SELECT retry_revision,retry_waiter,retry_in_flight FROM saga_steps WHERE step_id=?
                    """, step)).containsEntry("retry_revision", lookup.revision()).containsEntry("retry_waiter", lookup.nonce())
                    .containsEntry("retry_in_flight", null);
            jdbc.execute("DROP TRIGGER fail_attempt_trigger ON saga_attempts");

            var started = retry.consume(lookup, owner).orElseThrow();
            assertDurableIdentity(started, command, Action.QUERY_EFFECT);
            assertThat(retry.consume(lookup, owner)).isEmpty();
            assertPaymentCounts(step, 5, 0, 0, 1, 0);
            assertThat(jdbc.queryForMap("""
                    SELECT kind,sequence_no,slot_phase FROM saga_attempts WHERE attempt_id=?
                    """, started.attemptId())).containsEntry("kind", "QUERY").containsEntry("sequence_no", 1)
                    .containsEntry("slot_phase", "QUERY_EFFECT");
            assertThat(retry.complete(step, owner, started.attemptId(), Observation.QUERY_TIMEOUT, null, "TIMEOUT")).isTrue();
            assertPaymentGrid(step, owner, command, lookup.dueAt(), restart, 5, 1);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void durableRefundQueriesPreserveCanonicalIdentityAcrossGridAndRestart(boolean restart) {
        String id = order(databaseNow().plusSeconds(300));
        String payment = "PAY-R2-REFUND";
        // The retry grid must start with the same compensation authority as live dispatch.
        jdbc.update("INSERT INTO users(principal_id,username,password_hash,status) VALUES (?,?,?,'ACTIVE')",
                id,id,"fixture");
        jdbc.update("""
                UPDATE orders SET owner_principal_id=?,consent_status='VERIFIED',payment_method='MOCK_ACCOUNT',
                    payment_consent_at=clock_timestamp(),payment_consent_reference='CONSENT-1' WHERE order_id=?
                """,id,id);
        jdbc.update("UPDATE payment_obligations SET owner_principal_id=? WHERE order_id=?",id,id);
        jdbc.update("""
                INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id,opened_at)
                SELECT gen_random_uuid(),saga_id,order_id,'PAYMENT_REFUND','payment-service',?,clock_timestamp()
                FROM sagas WHERE order_id=?
                """,payment,id);
        recordCapture(id, id, payment, "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?", id);
        jdbc.update("UPDATE sagas SET branch='FAILURE',status='COMPENSATING' WHERE order_id=?", id);
        var holder = claim(id);
        var owner = new DurableRetryRepository.Owner(holder.token(), holder.generation());
        UUID intentId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", "REFUND").put("orderId", id)
                .put("intentId", intentId.toString()).put("commandId", commandId.toString())
                .put("paymentId", payment).put("reason", "ORDER_FAILED");
        var command = new Intent(intentId, "REFUND", commandId, "payment:refund:" + id + ":" + payment + ":v1",
                CanonicalJson.encode(payload), CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertIntent(id, holder.token(), holder.generation(), command)).isTrue();
        UUID step = durableStep(command);
        Instant anchor = databaseNow();
        withDurableTestClock(anchor, () -> {
            extendDurableFixtureLease(id, anchor);
            assertThat(retry.enroll(step, owner, OrderRetryPolicyConfig.demo())).isTrue();
            var send = retry.consume(retry.await(step, owner).orElseThrow(), owner).orElseThrow();
            assertDurableIdentity(send, command, Action.SEND);
            assertThat(retry.complete(step, owner, send.attemptId(), Observation.UNKNOWN, null, "TIMEOUT")).isTrue();
            assertPaymentGrid(step, owner, command, anchor, restart, 1, 0);
        });
    }

    private UUID durableStep(Intent command) {
        return jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, command.id());
    }

    private void extendDurableFixtureLease(String id, Instant start) {
        jdbc.update("UPDATE sagas SET lease_until=? WHERE order_id=?", Timestamp.from(start.plusSeconds(1000)), id);
    }

    private void assertPaymentGrid(UUID step, DurableRetryRepository.Owner owner, Intent command,
            Instant anchor, boolean restart, int sends, int lookups) {
        if (restart) {
            var missed = retry.await(step, owner).orElseThrow();
            setDurableTestClock(anchor.plusSeconds(42));
            assertThat(retry.recover(step, owner)).isTrue();
            assertThat(retry.consume(missed, owner)).isEmpty();
            assertThat(retry.recover(step, owner)).isFalse();
            assertPaymentCounts(step, sends, 0, 0, lookups, 0);
        }
        int fast = 0;
        int slow = 0;
        for (int second = restart ? 45 : 5; second <= 600; second += second < 60 ? 5 : 30) {
            var slot = retry.await(step, owner).orElseThrow();
            var due = anchor.plusSeconds(second);
            assertThat(slot.dueAt()).isEqualTo(due);
            assertThat(retry.consume(slot, owner)).isEmpty();
            setDurableTestClock(restart && second == 45 ? due.plus(1, ChronoUnit.MICROS) : due);
            var query = retry.consume(slot, owner).orElseThrow();
            boolean fastPhase = second <= 60;
            assertDurableIdentity(query, command, fastPhase ? Action.PAYMENT_FAST_QUERY : Action.PAYMENT_SLOW_QUERY);
            if (fastPhase) fast++;
            else slow++;
            assertPaymentCounts(step, sends, fast, slow, lookups, 0);
            assertThat(retry.complete(step, owner, query.attemptId(), Observation.QUERY_TIMEOUT, null, "TIMEOUT")).isTrue();
        }
        int mainQueries = (restart ? 4 : 12) + 18;
        assertThat(sagas.findAttempts(step).stream().filter(row -> row.kind().equals("QUERY"))
                .map(row -> row.sequenceNo())).containsExactlyElementsOf(
                        java.util.stream.IntStream.rangeClosed(1, mainQueries + lookups).boxed().toList());
        var background = retry.await(step, owner).orElseThrow();
        assertThat(background.dueAt()).isEqualTo(anchor.plusSeconds(900));
        setDurableTestClock(background.dueAt());
        var query = retry.consume(background, owner).orElseThrow();
        assertDurableIdentity(query, command, Action.BACKGROUND_QUERY);
        assertPaymentCounts(step, sends, restart ? 4 : 12, 18, lookups, 1);
        assertThat(jdbc.queryForMap("""
                SELECT kind,sequence_no FROM saga_attempts WHERE attempt_id=?
                """, query.attemptId())).containsEntry("kind", "BACKGROUND_QUERY").containsEntry("sequence_no", 1);
        assertThat(jdbc.queryForObject("SELECT unknown_since FROM saga_steps WHERE step_id=?", Timestamp.class, step))
                .isEqualTo(Timestamp.from(anchor));
        assertThat(jdbc.queryForMap("""
                SELECT command_id,idempotency_key,payload_hash FROM saga_intents WHERE intent_id=?
                """, command.id())).containsEntry("command_id", command.commandId())
                .containsEntry("idempotency_key", command.key()).containsEntry("payload_hash", command.hash());
    }

    private void assertPaymentCounts(UUID step, int sends, int fast, int slow, int lookups, int background) {
        assertThat(jdbc.queryForMap("""
                SELECT attempt_count,query_count,fast_query_count,slow_query_count,payment_lookup_count,
                    background_query_count FROM saga_steps WHERE step_id=?
                """, step)).containsEntry("attempt_count", sends).containsEntry("query_count", fast + slow)
                .containsEntry("fast_query_count", fast).containsEntry("slow_query_count", slow)
                .containsEntry("payment_lookup_count", lookups).containsEntry("background_query_count", background);
    }

    private static void assertDurableIdentity(DurableRetryRepository.Started started, Intent command, Action action) {
        assertThat(started).isEqualTo(new DurableRetryRepository.Started(started.attemptId(), command.id(),
                command.commandId(), command.key(), command.hash(), action));
    }

    @Test
    void durableInventoryQueriesDoNotInheritPaymentCap() {
        String id = order(databaseNow().plusSeconds(300));
        var claim = claim(id);
        var owner = new DurableRetryRepository.Owner(claim.token(), claim.generation());
        var intent = fixtureIntent(id, "CANCEL", "inventory-query:" + id);
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intent.id());
        assertThat(retry.enroll(step, owner, OrderRetryPolicyConfig.demo())).isTrue();
        jdbc.update("""
                UPDATE saga_steps SET query_count=30,status='UNKNOWN',failure_class='UNKNOWN',
                    retry_phase='QUERY_EFFECT',retry_reason='EFFECT_UNRESOLVED',next_attempt_at=NULL,
                    next_query_at=clock_timestamp(),unknown_since=clock_timestamp() WHERE step_id=?
                """, step);
        var started = retry.consume(retry.await(step, owner).orElseThrow(), owner).orElseThrow();
        assertThat(started.action()).isEqualTo(Action.QUERY_EFFECT);
        assertThat(jdbc.queryForMap("""
                SELECT query_count,attempt_count,background_query_count FROM saga_steps WHERE step_id=?
                """, step)).containsEntry("query_count", 31).containsEntry("attempt_count", 0)
                .containsEntry("background_query_count", 0);
    }

    private void withDurableTestClock(Instant initial, Runnable test) {
        jdbc.execute("CREATE SCHEMA durable_test_clock");
        jdbc.execute("CREATE TABLE durable_test_clock.time_value (value timestamptz NOT NULL)");
        jdbc.update("INSERT INTO durable_test_clock.time_value VALUES (?)", Timestamp.from(initial));
        jdbc.execute("""
                CREATE FUNCTION durable_test_clock.clock_timestamp() RETURNS timestamptz
                LANGUAGE sql VOLATILE AS $$ SELECT value FROM durable_test_clock.time_value $$
                """);
        try {
            test.run();
        } finally {
            jdbc.execute("DROP SCHEMA durable_test_clock CASCADE");
        }
    }

    private void setDurableTestClock(Instant time) {
        jdbc.update("UPDATE durable_test_clock.time_value SET value=?", Timestamp.from(time));
    }

    @Test
    void ttlPagesPreserveMicrosecondsAndAdvancePastDeniedCandidates() {
        Instant firstExpiry = databaseNow().minusSeconds(30);
        String liveHolder = order(firstExpiry);
        String unknown = order(firstExpiry);
        String eligible = order(firstExpiry.plus(1, ChronoUnit.MICROS));
        String future = order(databaseNow().plusSeconds(300));
        var original = claim(liveHolder);
        recordCapture(unknown, unknown, "UNKNOWN", "UNKNOWN", false, null, null);

        var first = scanner.scan(2, null);
        assertThat(first.candidates()).extracting(ExpiryCandidate::orderId)
                .containsExactlyElementsOf(List.of(liveHolder, unknown).stream().sorted().toList());
        assertThat(first.nextCursor()).isEqualTo(first.candidates().get(1));
        for (var candidate : first.candidates()) {
            assertThat(candidate.expireAt().toInstant()).isEqualTo(firstExpiry);
            assertThat(coordinator.claim(candidate)).isEmpty();
        }

        var last = scanner.scan(2, first.nextCursor());
        assertThat(last.candidates()).extracting(ExpiryCandidate::orderId).containsExactly(eligible);
        var candidate = last.candidates().get(0);
        assertThat(candidate.expireAt().toInstant()).isEqualTo(firstExpiry.plus(1, ChronoUnit.MICROS));
        assertThat(last.nextCursor()).isNull();
        assertThat(coordinator.claim(candidate)).contains(currentClaim(eligible).orElseThrow().token());
        assertThat(status(eligible)).isEqualTo("EXPIRING");
        assertThat(sagaBranch(eligible)).isEqualTo("EXPIRY");
        assertThat(currentClaim(liveHolder)).contains(original);
        assertThat(status(unknown)).isEqualTo("PENDING");
        assertThat(status(future)).isEqualTo("PENDING");
        assertThat(scanner.scan(2, null)).isEqualTo(first);
        assertThatThrownBy(() -> scanner.scan(0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scanner.scan(TtlCandidateScanner.MAX_PAGE_SIZE + 1, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exactDatabaseClockEqualityAllowsExpiryAndRejectsOtherwiseEligibleConfirm() {
        Instant expiry = databaseNow().plusSeconds(300);
        String id = order(expiry);
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-TTL", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        commitInventory(id);
        var owner = currentClaim(id).orElseThrow();

        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            // Restrict the clock override to this connection and this rollback-only transaction.
            jdbc.execute("CREATE SCHEMA ttl_test_clock");
            jdbc.execute("""
                    CREATE FUNCTION ttl_test_clock.clock_timestamp() RETURNS timestamptz
                    LANGUAGE sql VOLATILE AS $$ SELECT current_setting('ttl_test.clock')::timestamptz $$
                    """);
            jdbc.execute("SET LOCAL search_path = ttl_test_clock, pg_catalog, public");
            jdbc.update("UPDATE sagas SET lease_until=expire_at + interval '30 seconds' "
                    + "FROM orders WHERE sagas.order_id=orders.order_id AND orders.order_id=?", id);
            setDatabaseTestClock(expiry.minus(1, ChronoUnit.MICROS));
            assertThat(scanner.scan(2, null).candidates()).isEmpty();
            assertThat(machine.claimExpired(id, owner.token(), owner.generation())).isNull();

            // Positive control: Confirm can win with the same evidence just before the cutoff.
            jdbc.execute("SAVEPOINT before_ttl");
            assertThat(machine.confirm(id, owner.token(), owner.generation())).isEqualTo(Transition.APPLIED);
            jdbc.execute("ROLLBACK TO SAVEPOINT before_ttl");

            setDatabaseTestClock(expiry);
            assertThat(jdbc.queryForObject(
                    "SELECT expire_at=clock_timestamp() FROM orders WHERE order_id=?", Boolean.class, id)).isTrue();
            assertThat(scanner.scan(2, null).candidates()).extracting(ExpiryCandidate::orderId).containsExactly(id);
            assertThat(machine.confirm(id, owner.token(), owner.generation())).isEqualTo(Transition.REJECTED);
            jdbc.update("UPDATE sagas SET lease_until=? WHERE order_id=?", Timestamp.from(expiry), id);
            assertThat(machine.claimExpired(id)).isNotNull().isNotEqualTo(owner.token());
            assertThat(status(id)).isEqualTo("EXPIRING");
            assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
            assertThat(count("outbox_events")).isZero();
            tx.setRollbackOnly();
        });
    }

    @Test
    void independentTtlClaimRejectsAmbientTransactionAndDoesNotDispatch() {
        String id = order(databaseNow().minusSeconds(30));
        recordCapture(id, id, "CAPTURE-IN-FLIGHT", "IN_PROGRESS", false, null, null);
        jdbc.update("UPDATE sagas SET lease_until=clock_timestamp() - interval '1 second', "
                + "claimed_at=clock_timestamp() - interval '31 seconds' WHERE order_id=?", id);
        var existing = currentClaim(id).orElseThrow();
        var candidate = scanner.scan(2, null).candidates().get(0);
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                assertThatThrownBy(() -> coordinator.claim(candidate))
                        .isInstanceOf(IllegalTransactionStateException.class));
        assertThat(status(id)).isEqualTo("PENDING");
        var token = coordinator.claim(candidate).orElseThrow();
        var claim = currentClaim(id).orElseThrow();
        assertThat(claim.token()).isEqualTo(token).isNotEqualTo(existing.token());
        assertThat(claim.generation()).isEqualTo(existing.generation() + 1);
        assertThat(status(id)).isEqualTo("EXPIRING");
        assertThat(sagaStatus(id)).isEqualTo("RECONCILING");
        assertThat(persistence.insertIntent(id, existing.token(), existing.generation(), intent("CANCEL", "stale")))
                .isFalse();
        assertThat(machine.expire(id, token, claim.generation())).isEqualTo(Transition.REJECTED);
        assertThat(count("saga_attempts")).isZero();
        assertThat(count("outbox_events")).isZero();
        assertThat(application.getBeansOfType(ScheduledTaskHolder.class).values())
                .allSatisfy(holder -> assertThat(holder.getScheduledTasks()).isEmpty());
    }

    @Test
    void staleTtlCandidateCannotChangeOrderAfterAnotherTransactionFinalizesExpiry() {
        String id = order(databaseNow().minusSeconds(30));
        recordReservation(id, "NOT_CREATED", true, null);
        var candidate = scanner.scan(2, null).candidates().get(0);

        UUID token = claimExpired(id);
        assertThat(expire(id, token)).isEqualTo(Transition.APPLIED);
        var terminalOrder = jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", id);
        var terminalSaga = jdbc.queryForMap("SELECT * FROM sagas WHERE order_id=?", id);
        assertThat(coordinator.claim(candidate)).isEmpty();
        assertThat(jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", id)).isEqualTo(terminalOrder);
        assertThat(jdbc.queryForMap("SELECT * FROM sagas WHERE order_id=?", id)).isEqualTo(terminalSaga);
        assertThat(count("outbox_events")).isOne();
    }

    @Test
    void failureAndExpiryCannotOverrideTheWinningBranch() {
        String failed = compensatingOrder();
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() - interval '1 second' WHERE order_id=?", failed);
        assertThat(machine.claimExpired(failed)).isNull();
        assertThat(sagaBranch(failed)).isEqualTo("FAILURE");
        assertThat(status(failed)).isEqualTo("COMPENSATING");

        String expired = order(databaseNow().minusSeconds(30));
        recordCapture(expired, expired, "PAY-TTL-FAILED", "FAILED", true, null, null);
        assertThat(claimExpired(expired)).isNotNull();
        assertThat(startCompensation(expired, "PAYMENT_FAILED")).isEqualTo(Transition.REJECTED);
        assertThat(sagaBranch(expired)).isEqualTo("EXPIRY");
        assertThat(status(expired)).isEqualTo("EXPIRING");
    }

    @Test
    void independentTtlWorkersReturnOneCommittedToken() throws Exception {
        String id = order(databaseNow().minusSeconds(30));
        var candidate = scanner.scan(2, null).candidates().get(0);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Optional<UUID>> task = () -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Claim start timed out");
                return coordinator.claim(candidate);
            };
            var first = workers.submit(task);
            var second = workers.submit(task);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.stream.Stream.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))
                    .flatMap(Optional::stream).toList()).containsExactly(currentClaim(id).orElseThrow().token());
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiryClaimCommitFailureRollsBackAuthority(boolean liveHolder) {
        String id = order(databaseNow().minusSeconds(30));
        var candidate = scanner.scan(2, null).candidates().get(0);
        var holder = liveHolder ? claim(id) : null;
        var orderBefore = jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", id);
        var sagaBefore = jdbc.queryForMap("SELECT * FROM sagas WHERE order_id=?", id);
        jdbc.execute("""
                CREATE FUNCTION reject_committed_expiry() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'deferred TTL claim failure'; END $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER reject_committed_expiry AFTER UPDATE ON sagas
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.branch = 'EXPIRY') EXECUTE FUNCTION reject_committed_expiry()
                """);
        try {
            assertThatThrownBy(() -> {
                if (holder == null) {
                    coordinator.claim(candidate);
                } else {
                    machine.claimExpired(id, holder.token(), holder.generation());
                }
            }).hasStackTraceContaining("deferred TTL claim failure");
            assertThat(jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", id)).isEqualTo(orderBefore);
            assertThat(jdbc.queryForMap("SELECT * FROM sagas WHERE order_id=?", id)).isEqualTo(sagaBefore);
            assertThat(count("outbox_events")).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER reject_committed_expiry ON sagas");
            jdbc.execute("DROP FUNCTION reject_committed_expiry()");
        }
    }

    @Test
    void liveHolderExpiryMustFenceThePreviousForwardGeneration() {
        String id = order(databaseNow().minusSeconds(30));
        var forward = claim(id);
        jdbc.update("UPDATE sagas SET forward_dispatch_open=true WHERE order_id=?", id);
        var continued = persistence.continueWithCurrentClaim(id, forward.token(), forward.generation());
        assertThat(continued).contains(forward);
        var renewed = persistence.renewLease(id, forward.token(), forward.generation(), Duration.ofSeconds(60))
                .orElseThrow();
        assertThat(renewed.token()).isEqualTo(forward.token());
        assertThat(renewed.generation()).isEqualTo(forward.generation());

        assertThat(machine.claimExpired(id)).isNull();
        assertThat(machine.claimExpired(id, UUID.randomUUID(), forward.generation())).isNull();
        assertThat(machine.claimExpired(id, forward.token(), forward.generation() - 1)).isNull();
        assertThat(currentClaim(id)).contains(renewed);

        var expiry = machine.claimExpired(id, forward.token(), forward.generation());
        assertThat(expiry).isNotNull();
        assertThat(expiry.token()).isNotEqualTo(forward.token());
        assertThat(expiry.generation()).isEqualTo(forward.generation() + 1);
        assertThat(currentClaim(id)).contains(expiry);
        assertThat(status(id)).isEqualTo("EXPIRING");
        assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
        assertThat(jdbc.queryForObject("""
                SELECT NOT forward_dispatch_open AND lease_until=claimed_at+interval '30 seconds'
                FROM sagas WHERE order_id=?
                """, Boolean.class, id)).isTrue();
        assertThat(machine.claimExpired(id, expiry.token(), expiry.generation())).isNull();
        assertThat(currentClaim(id)).contains(expiry);
        assertThat(persistence.renewLease(id, forward.token(), forward.generation(), Duration.ofSeconds(30))).isEmpty();
        assertThat(persistence.continueWithCurrentClaim(id, expiry.token(), expiry.generation())).contains(expiry);
        assertThat(count("saga_attempts")).isZero();
        assertThat(count("saga_intents")).isZero();
        assertThat(count("outbox_events")).isZero();

        assertThat(persistence.insertIntent(id, forward.token(), forward.generation(), intent("CANCEL", "old-pair"))).isFalse();
        assertThat(persistence.insertIntent(id, expiry.token(), forward.generation(), intent("CANCEL", "old-generation")))
                .isFalse();
        assertThat(persistence.insertIntent(id, forward.token(), expiry.generation(), intent("CANCEL", "old-token")))
                .isFalse();
        assertThat(persistence.insertIntent(id, expiry.token(), expiry.generation(), intent("CANCEL", "expiry-pair")))
                .isTrue();
    }

    private Instant databaseNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    private void setDatabaseTestClock(Instant instant) {
        jdbc.queryForObject("SELECT set_config('ttl_test.clock', ?, true)", String.class, instant.toString());
    }

    @Test
    void competingOutboxWorkersCannotClaimTheSameEvent() throws Exception {
        String id = confirmedOrderWithOutbox();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<OutboxClaim>> first = pool.submit(() -> {
                start.await();
                return outboxPublisher.claimDueBatch(1, Duration.ofSeconds(30));
            });
            Future<List<OutboxClaim>> second = pool.submit(() -> {
                start.await();
                return new OutboxPublisherRepository(jdbc).claimDueBatch(1, Duration.ofSeconds(30));
            });
            start.countDown();

            var firstClaims = first.get(10, TimeUnit.SECONDS);
            var secondClaims = second.get(10, TimeUnit.SECONDS);
            assertThat(firstClaims.size() + secondClaims.size()).isOne();
            assertThat(firstClaims.isEmpty() ? secondClaims : firstClaims)
                    .extracting(OutboxClaim::orderId).containsExactly(id);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void publisherDoesNotClaimLegacyRowsWithoutCanonicalEnvelope() {
        String id = confirmedOrderWithOutbox();
        UUID eventId = jdbc.queryForObject("SELECT event_id FROM outbox_events WHERE order_id=?", UUID.class, id);
        jdbc.update("""
                UPDATE outbox_events
                SET aggregate_version=NULL, envelope=NULL, exchange_name=NULL, routing_key=NULL
                WHERE event_id=?
                """, eventId);

        assertThat(outboxPublisher.claimDueBatch(10, Duration.ofSeconds(30))).isEmpty();
        assertThat(jdbc.queryForObject("SELECT publish_status FROM outbox_events WHERE event_id=?", String.class,
                eventId)).isEqualTo("NEW");
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void outboxLeaseTakeoverFencesStaleWorkersAndRequiresRoutedConfirmation() {
        String id = confirmedOrderWithOutbox();
        OutboxClaim oldClaim = outboxPublisher.claimDueBatch(1, Duration.ofSeconds(30)).get(0);
        jdbc.update("""
                UPDATE outbox_events
                SET lease_until=clock_timestamp()-interval '1 second', next_attempt_at=clock_timestamp()
                WHERE event_id=?
                """, oldClaim.eventId());

        OutboxClaim newClaim = outboxPublisher.claimDueBatch(1, Duration.ofSeconds(30)).get(0);
        assertThat(newClaim.claimToken()).isNotEqualTo(oldClaim.claimToken());
        assertThat(outboxPublisher.markPublished(oldClaim, new PublishResult(true, false, true))).isFalse();
        assertThat(outboxPublisher.recordFailure(oldClaim, "BROKER_TIMEOUT", RetryPolicy.defaults())).isFalse();
        assertThat(outboxPublisher.markPublished(newClaim, new PublishResult(true, true, true))).isFalse();
        assertThat(outboxPublisher.markPublished(newClaim, new PublishResult(true, false, false))).isFalse();
        assertThat(jdbc.queryForObject("SELECT publish_status FROM outbox_events WHERE event_id=?", String.class,
                newClaim.eventId())).isEqualTo("NEW");

        assertThat(outboxPublisher.markPublished(newClaim, new PublishResult(true, false, true))).isTrue();
        assertThat(jdbc.queryForObject("SELECT publish_status FROM outbox_events WHERE event_id=?", String.class,
                newClaim.eventId())).isEqualTo("PUBLISHED");
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void outboxRetryScheduleAndImmutableEnvelopeSurviveRepositoryRestart() {
        String id = confirmedOrderWithOutbox();
        OutboxClaim first = outboxPublisher.claimDueBatch(1, Duration.ofSeconds(30)).get(0);
        assertThat(first.attemptCount()).isEqualTo(1);
        assertThat(outboxPublisher.recordFailure(first, "BROKER_NACK", RetryPolicy.defaults())).isTrue();
        var afterFirstFailure = jdbc.queryForMap("""
                SELECT attempt_count, publish_status, next_attempt_at, last_error
                FROM outbox_events WHERE event_id=?
                """, first.eventId());
        assertThat(afterFirstFailure.get("attempt_count")).isEqualTo(1);
        assertThat(afterFirstFailure.get("publish_status")).isEqualTo("NEW");
        assertThat(afterFirstFailure.get("last_error")).isEqualTo("BROKER_NACK");
        Double delayMillis = jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM (next_attempt_at-clock_timestamp())) * 1000
                FROM outbox_events WHERE event_id=?
                """, Double.class, first.eventId());
        assertThat(delayMillis).isBetween(500.0, 1300.0);

        jdbc.update("UPDATE outbox_events SET next_attempt_at=clock_timestamp() WHERE event_id=?", first.eventId());
        OutboxClaim retry = new OutboxPublisherRepository(jdbc)
                .claimDueBatch(1, Duration.ofSeconds(30)).get(0);
        assertThat(retry.attemptCount()).isEqualTo(2);
        assertThat(retry.eventId()).isEqualTo(first.eventId());
        assertThat(retry.payloadJson()).isEqualTo(first.payloadJson());
        assertThat(retry.payloadHash()).isEqualTo(first.payloadHash());
        assertThat(retry.envelopeJson()).isEqualTo(first.envelopeJson());
        assertThat(retry.exchangeName()).isEqualTo(first.exchangeName());
        assertThat(retry.routingKey()).isEqualTo(first.routingKey());
        assertThat(retry.orderId()).isEqualTo(id);
        assertThat(outboxPublisher.recordFailure(retry, "BROKER_TIMEOUT", RetryPolicy.defaults())).isTrue();
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void outboxUsesBackgroundIntervalAfterTheEighthSend() {
        String id = confirmedOrderWithOutbox();
        UUID eventId = jdbc.queryForObject("SELECT event_id FROM outbox_events WHERE order_id=?", UUID.class, id);
        jdbc.update("UPDATE outbox_events SET attempt_count=7 WHERE event_id=?", eventId);

        OutboxClaim eighthAttempt = outboxPublisher.claimDueBatch(1, Duration.ofSeconds(30)).get(0);
        assertThat(eighthAttempt.attemptCount()).isEqualTo(8);
        assertThat(outboxPublisher.recordFailure(eighthAttempt, "BROKER_UNAVAILABLE", RetryPolicy.defaults())).isTrue();
        Double delayMillis = jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM (next_attempt_at-clock_timestamp())) * 1000
                FROM outbox_events WHERE event_id=?
                """, Double.class, eventId);
        assertThat(delayMillis).isBetween(58_000.0, 62_000.0);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9})
    void outboxCrashPreservesRetryScheduleAcrossRepositoryRestart(int attempt) {
        String id = confirmedOrderWithOutbox();
        UUID eventId = jdbc.queryForObject("SELECT event_id FROM outbox_events WHERE order_id=?", UUID.class, id);
        jdbc.update("UPDATE outbox_events SET attempt_count=? WHERE event_id=?", attempt - 1, eventId);

        Duration lease = Duration.ofSeconds(30);
        List<Integer> expectedDelays = List.of(1, 2, 4, 8, 16, 32, 60, 60, 60, 60);
        OutboxClaim crashed = outboxPublisher.claimDueBatch(1, lease).get(0);
        assertThat(crashed.attemptCount()).isEqualTo(attempt);
        assertThat(nextOutboxAttempt(eventId))
                .isEqualTo(crashed.leaseUntil().minus(lease).plusSeconds(expectedDelays.get(attempt - 1)));

        // Expire only the lease so the background attempts use the schedule saved at claim.
        jdbc.update("UPDATE outbox_events SET lease_until=clock_timestamp() WHERE event_id=?", eventId);
        OutboxPublisherRepository restarted = new OutboxPublisherRepository(jdbc);
        if (attempt >= 8) {
            assertThat(restarted.claimDueBatch(1, lease)).isEmpty();
        }

        jdbc.update("""
                UPDATE outbox_events
                SET lease_until=clock_timestamp()+interval '1 minute',
                    next_attempt_at=clock_timestamp()-interval '1 day'
                WHERE event_id=?
                """, eventId);
        assertThat(restarted.claimDueBatch(1, lease)).isEmpty();
        jdbc.update("UPDATE outbox_events SET lease_until=clock_timestamp() WHERE event_id=?", eventId);

        OutboxClaim retry = restarted.claimDueBatch(1, lease).get(0);
        assertThat(retry.attemptCount()).isEqualTo(attempt + 1);
        assertThat(retry.claimToken()).isNotEqualTo(crashed.claimToken());
        assertThat(retry.eventId()).isEqualTo(eventId);
        assertThat(retry.payloadJson()).isEqualTo(crashed.payloadJson());
        assertThat(retry.payloadHash()).isEqualTo(crashed.payloadHash());
        assertThat(retry.envelopeJson()).isEqualTo(crashed.envelopeJson());
        assertThat(retry.exchangeName()).isEqualTo(crashed.exchangeName());
        assertThat(retry.routingKey()).isEqualTo(crashed.routingKey());

        Instant nextAttempt = retry.leaseUntil().minus(lease).plusSeconds(expectedDelays.get(attempt));
        assertThat(nextOutboxAttempt(eventId)).isEqualTo(nextAttempt);
        assertThat(restarted.recordFailure(crashed, "BROKER_TIMEOUT", RetryPolicy.defaults())).isFalse();
        assertThat(restarted.markPublished(crashed, new PublishResult(true, false, true))).isFalse();
        assertThat(nextOutboxAttempt(eventId)).isEqualTo(nextAttempt);
        assertThat(restarted.claimDueBatch(1, lease)).isEmpty();
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void outboxFailureCannotShortenPersistedSchedule() {
        String id = confirmedOrderWithOutbox();
        RetryPolicy policy = new RetryPolicy(List.of(Duration.ofSeconds(3)), Duration.ofSeconds(10));
        Duration lease = Duration.ofSeconds(30);
        OutboxClaim claim = outboxPublisher.claimDueBatch(1, lease, policy).get(0);
        assertThat(nextOutboxAttempt(claim.eventId())).isEqualTo(claim.leaseUntil().minus(lease).plusSeconds(3));

        jdbc.update("""
                UPDATE outbox_events SET next_attempt_at=clock_timestamp()+interval '1 minute' WHERE event_id=?
                """, claim.eventId());
        Instant nextAttempt = nextOutboxAttempt(claim.eventId());

        assertThat(outboxPublisher.recordFailure(claim, "BROKER_NACK", policy)).isTrue();
        assertThat(nextOutboxAttempt(claim.eventId())).isEqualTo(nextAttempt);
        assertThat(outboxPublisher.claimDueBatch(1, lease, policy)).isEmpty();
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    private Instant nextOutboxAttempt(UUID eventId) {
        return jdbc.queryForObject("SELECT next_attempt_at FROM outbox_events WHERE event_id=?",
                Timestamp.class, eventId).toInstant();
    }

    @Test
    void verifiedReservationRejectsStaleUnknownAndNotCreated() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordReservation(id, "UNKNOWN", false, "RESERVE"))
                .isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordReservation(id, "NOT_CREATED", true, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT reservation_status FROM orders WHERE order_id=?", String.class, id))
                .isEqualTo("RESERVED");
        recordReservation(id, "RELEASED", true, null);
    }

    @Test
    void verifiedCaptureRefundAndCompletedStepRejectStaleUpdates() {
        String captureOrder = order(Instant.now().plusSeconds(300));
        recordCapture(captureOrder, captureOrder, "PAY-1", "FAILED", true, null, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recordCapture(
                captureOrder, captureOrder, "PAY-1", "UNKNOWN", false, null, null));

        String refundOrder = order(Instant.now().plusSeconds(300));
        recordRefund(refundOrder, "REF-1", "FAILED", true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordRefund(refundOrder, "REF-1", "UNKNOWN", false));

        UUID step = compensationStep(refundOrder, "REFUND", "SUCCEEDED", 1, Instant.now());
        var owner = claim(refundOrder);
        assertThat(sagas.updateStep(step, "SUCCEEDED", "UNKNOWN", "UNKNOWN", "{}", null,
                Instant.now(), Instant.now(), "late timeout", owner.token(), owner.generation())).isZero();
    }

    @Test
    void identicalVerifiedResultsReplayButConflictingResultsDoNotOverwrite() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordReservation(id, "RESERVED", true, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordReservation(id, "REJECTED", true, null));

        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordCapture(id, id, "PAY-1", "FAILED", true, null, null));

        recordRefund(id, "REF-1", "SUCCEEDED", true);
        recordRefund(id, "REF-1", "SUCCEEDED", true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordRefund(id, "REF-1", "FAILED", true));

        commitInventory(id);
        assertThat(confirm(id)).isEqualTo(Transition.APPLIED);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recordReservation(id, "RESERVED", true, null));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND"));
        assertThat(status(id)).isEqualTo("CONFIRMED");
        assertThat(count("outbox_events")).isOne();
    }

    @Test
    void notCreatedMustBeVerifiedBeforeFailedOrExpiredCanBeFinalized() {
        String failed = order(Instant.now().plusSeconds(300));
        recordCapture(failed, failed, "PAY-1", "FAILED", true, null, null);
        assertThat(startCompensation(failed, "PAYMENT_FAILED")).isEqualTo(Transition.APPLIED);
        assertThat(fail(failed)).isEqualTo(Transition.REJECTED);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                recordReservation(failed, "NOT_CREATED", false, null));
        recordReservation(failed, "NOT_CREATED", true, null);
        assertThat(fail(failed)).isEqualTo(Transition.APPLIED);

        String expired = order(Instant.now().minusSeconds(1));
        UUID token = claimExpired(expired);
        assertThat(expire(expired, token)).isEqualTo(Transition.REJECTED);
        recordReservation(expired, "NOT_CREATED", true, null);
        assertThat(expire(expired, token)).isEqualTo(Transition.APPLIED);
    }

    @Test
    void confirmationRequiresVerifiedEvidenceAndWritesOneOutboxEvent() {
        String id = order(Instant.now().plusSeconds(300));
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);
        recordReservation(id, "RESERVED", true, null);
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);
        UUID commandId = commitInventory(id).commandId();

        assertThat(confirm(id)).isEqualTo(Transition.APPLIED);
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);
        assertThat(status(id)).isEqualTo("CONFIRMED");
        assertThat(count("outbox_events")).isOne();
        assertThat(sagaStatus(id)).isEqualTo("COMPLETED");
        assertEvent(id, "OrderConfirmed", "CONFIRMED", "confirmedAt", null);
        assertThat(jdbc.queryForObject("SELECT command_id FROM outbox_events WHERE aggregate_id=?",
                UUID.class, id)).isEqualTo(commandId);
    }

    @Test
    void captureForWrongOrderOrWrongMoneyCannotConfirm() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recordCapture(
                id, "ORD-other", "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND"));
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("99.00"), "VND");
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);
    }

    @Test
    void unknownIsNotFailureAndBlocksExpiration() {
        String id = order(Instant.now().minusSeconds(1));
        recordCapture(id, id, "PAY-1", "UNKNOWN", false, null, null);
        assertThat(claimExpired(id)).isNull();
        assertThat(status(id)).isEqualTo("PENDING");
    }

    @Test
    void competingConfirmAndExpireAllowOnlyOneBranch() throws Exception {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        commitInventory(id);
        var start = new CountDownLatch(1);
        var entered = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var confirm = pool.submit(() -> { start.await(); entered.countDown(); return confirm(id); });
            var expire = pool.submit(() -> { start.await(); entered.countDown(); return claimExpired(id); });
            new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
                jdbc.queryForObject("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", String.class, id);
                start.countDown();
                try { entered.await(); } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", id);
            });
            var confirmation = confirm.get();
            var token = expire.get();
            int winners = (confirmation == Transition.APPLIED ? 1 : 0) + (token != null ? 1 : 0);
            assertThat(winners).isLessThanOrEqualTo(1);
            if (winners == 0) token = claimExpired(id);
            assertThat((confirmation == Transition.APPLIED) ^ (token != null)).isTrue();
            assertThat(status(id)).isIn("CONFIRMED", "EXPIRING");
        } finally { pool.shutdownNow(); }
    }

    @Test
    void confirmWinsWhenCommittedBeforeTtl() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        commitInventory(id);
        assertThat(confirm(id)).isEqualTo(Transition.APPLIED);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp()-interval '1 second' WHERE order_id=?", id);
        assertThat(claimExpired(id)).isNull();
        assertThat(status(id)).isEqualTo("CONFIRMED");
    }

    @Test
    void expirationWinsAfterTtl() {
        String id = order(Instant.now().minusSeconds(1));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        assertThat(claimExpired(id)).isNotNull();
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);
        assertThat(status(id)).isEqualTo("EXPIRING");
    }

    @Test
    void attemptInsertAndCounterAreAtomicOnRollbackAndUnderConcurrency() throws Exception {
        String id = order(Instant.now().plusSeconds(300));
        var owner = claim(id);
        var command = fixtureIntent(id, "RELEASE", "send-concurrency",
                "{\"orderId\":\"%s\",\"reservationId\":\"%s\"}".formatted(id, reservationId(id)));
        jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?", id);
        jdbc.update("UPDATE sagas SET branch='FAILURE',status='COMPENSATING' WHERE order_id=?", id);
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, command.id());
        jdbc.execute("CREATE FUNCTION fail_attempt_insert() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN RAISE EXCEPTION 'attempt failure'; END $$");
        jdbc.execute("CREATE TRIGGER fail_attempt_trigger BEFORE INSERT ON saga_attempts "
                + "FOR EACH ROW EXECUTE FUNCTION fail_attempt_insert()");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                sagas.insertAttempt(step, "SEND", owner.token(), owner.generation()))
                .hasMessageContaining("attempt failure");
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM saga_steps WHERE step_id=?", Integer.class, step)).isZero();
        jdbc.execute("DROP TRIGGER fail_attempt_trigger ON saga_attempts");
        jdbc.execute("DROP FUNCTION fail_attempt_insert()");

        int workers = 8;
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<UUID>>();
            for (int i = 0; i < workers; i++) futures.add(pool.submit(() -> {
                start.await();
                try {
                    return sagas.insertAttempt(step, "SEND", owner.token(), owner.generation());
                } catch (IllegalStateException rejected) {
                    assertThat(rejected).hasMessageContaining("no current dispatch right");
                    return null;
                }
            }));
            start.countDown();
            int granted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS) != null) granted++;
            assertThat(granted).isOne();
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM saga_steps WHERE step_id=?", Integer.class, step))
                .isOne();
        assertThat(jdbc.queryForList("SELECT sequence_no FROM saga_attempts WHERE step_id=? ORDER BY sequence_no",
                Integer.class, step)).containsExactly(1);
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, id);
        var current = persistence.takeoverExpiredLease(id, owner.generation(), Duration.ofSeconds(30)).orElseThrow();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                sagas.insertAttempt(step, "SEND", owner.token(), owner.generation()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(sagas.updateStep(step, "NOT_STARTED", "UNKNOWN", "UNKNOWN", "{}", null,
                Instant.now(), Instant.now(), "stale", owner.token(), owner.generation())).isZero();
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM saga_steps WHERE step_id=?", Integer.class, step))
                .isOne();
        assertThat(sagas.updateStep(step, "NOT_STARTED", "UNKNOWN", "UNKNOWN", "{}", null,
                Instant.now(), Instant.now(), "current", current.token(), current.generation())).isOne();
    }

    @Test
    void compensationFailureAndRetryRequireExhaustedDueStep() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "FAILED", true, null, null);
        assertThat(startCompensation(id, "PAYMENT_FAILED")).isEqualTo(Transition.APPLIED);
        UUID step = compensationStep(id, "RELEASE", "IN_PROGRESS", "TRANSIENT", 4, Instant.now().minusSeconds(1));
        assertThat(compensationFailed(id)).isEqualTo(Transition.REJECTED);
        jdbc.update("UPDATE saga_steps SET attempt_count=5,last_error=NULL WHERE step_id=?", step);
        assertThat(compensationFailed(id)).isEqualTo(Transition.REJECTED);
        jdbc.update("UPDATE saga_steps SET last_error='connection timeout',next_attempt_at=NULL WHERE step_id=?", step);
        assertThat(compensationFailed(id)).isEqualTo(Transition.REJECTED);
        jdbc.update("UPDATE saga_steps SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE step_id=?", step);
        assertThat(compensationFailed(id)).isEqualTo(Transition.APPLIED);
        jdbc.update("UPDATE saga_steps SET next_attempt_at=clock_timestamp()+interval '1 hour' WHERE step_id=?", step);
        assertThat(retryCompensation(id)).isEqualTo(Transition.REJECTED);
        jdbc.update("UPDATE saga_steps SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE step_id=?", step);
        assertThat(retryCompensation(id)).isEqualTo(Transition.APPLIED);

        String business = compensatingOrder();
        compensationStep(business, "RELEASE", "FAILED", "BUSINESS", 5, Instant.now().minusSeconds(1));
        assertThat(compensationFailed(business)).isEqualTo(Transition.REJECTED);

        String unknown = compensatingOrder();
        compensationStep(unknown, "RELEASE", "UNKNOWN", "UNKNOWN", 5, Instant.now().minusSeconds(1));
        assertThat(compensationFailed(unknown)).isEqualTo(Transition.REJECTED);
    }

    @Test
    void expirationKeepsOrderExpiringWhenCompensationNeedsBackgroundRetry() {
        String id = order(Instant.now().minusSeconds(1));
        UUID token = claimExpired(id);
        assertThat(token).isNotNull();
        compensationStep(id, "RELEASE", "IN_PROGRESS", "TRANSIENT", 5, Instant.now().minusSeconds(1));
        assertThat(compensationFailed(id)).isEqualTo(Transition.APPLIED);
        assertThat(status(id)).isEqualTo("EXPIRING");
        assertThat(sagaStatus(id)).isEqualTo("COMPENSATION_FAILED");
        assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
        assertThat(retryCompensation(id)).isEqualTo(Transition.APPLIED);
        assertThat(status(id)).isEqualTo("EXPIRING");
        assertThat(sagaStatus(id)).isEqualTo("COMPENSATING");
        assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
    }

    @Test
    void twoWorkersCannotClaimAndStaleWorkerCannotComplete() throws Exception {
        String id = order(Instant.now().minusSeconds(1));
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        UUID first;
        UUID second;
        try {
            var a = pool.submit(() -> { start.await(); return claimExpired(id); });
            var b = pool.submit(() -> { start.await(); return claimExpired(id); });
            start.countDown(); first = a.get(); second = b.get();
        } finally { pool.shutdownNow(); }
        assertThat((first == null ? 0 : 1) + (second == null ? 0 : 1)).isOne();
        UUID old = first != null ? first : second;
        jdbc.update("UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',"
                + "lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?", id);
        long observed = currentClaim(id).orElseThrow().generation();
        assertThat(machine.takeOverExpired(id, old, observed - 1)).isNull();
        UUID replacement = machine.takeOverExpired(id, old, observed);
        assertThat(replacement).isNotNull().isNotEqualTo(old);
        assertThat(expire(id, old)).isEqualTo(Transition.REJECTED);
    }

    @Test
    void outboxFailureRollsBackTerminalOrderAndSaga() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        commitInventory(id);
        jdbc.execute("CREATE FUNCTION fail_outbox_insert() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'fail'; END $$");
        jdbc.execute("CREATE TRIGGER fail_outbox_trigger BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION fail_outbox_insert()");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> confirm(id));
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(sagaStatus(id)).isEqualTo("RUNNING");
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    void compensationCannotFinishUntilAllRequiredEvidenceIsVerified() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "FAILED", true, null, null);
        assertThat(startCompensation(id, "PAYMENT_FAILED")).isEqualTo(Transition.APPLIED);
        assertThat(fail(id)).isEqualTo(Transition.REJECTED);

        recordReservation(id, "RELEASED", true, null);
        assertThat(fail(id)).isEqualTo(Transition.APPLIED);
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(count("outbox_events")).isOne();
        assertEvent(id, "OrderFailed", "FAILED", "failedAt", "PAYMENT_FAILED");
    }

    @Test
    void orderFailedPreservesInventoryReasonFromClaimedBranch() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "REJECTED", true, null);
        assertThat(startCompensation(id, "INVENTORY_REJECTED")).isEqualTo(Transition.APPLIED);
        assertThat(fail(id)).isEqualTo(Transition.APPLIED);
        assertEvent(id, "OrderFailed", "FAILED", "failedAt", "INVENTORY_REJECTED");
    }

    @Test
    void expirationRequiresCurrentLeaseAndCompletedRefundForCapturedPayment() {
        String id = order(Instant.now().minusSeconds(1));
        recordReservation(id, "RELEASED", true, null);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        UUID token = claimExpired(id);
        assertThat(token).isNotNull();
        assertThat(expire(id, token)).isEqualTo(Transition.REJECTED);
        recordRefund(id, "REF-1", "SUCCEEDED", true);
        assertThat(expire(id, token)).isEqualTo(Transition.APPLIED);
        assertThat(status(id)).isEqualTo("EXPIRED");
        assertEvent(id, "OrderExpired", "EXPIRED", "expiredAt", null);
    }

    @Test
    void lateCaptureReopensSameSagaForIdempotentRefundTracking() {
        String id = order(Instant.now().minusSeconds(1));
        recordReservation(id, "NOT_CREATED", true, null);
        UUID attempt = fixtureAttempt(id);
        UUID token = claimExpired(id);
        assertThat(expire(id, token)).isEqualTo(Transition.APPLIED);
        UUID sagaId = jdbc.queryForObject("SELECT saga_id FROM sagas WHERE order_id=?", UUID.class, id);
        var terminalOrder = jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", id);

        var late = captureEvidence(id, attempt, "PAY-LATE", "SUCCEEDED", new BigDecimal("100.00"), "VND", false);
        assertThat(machine.reopenLateCapture(id, late.id())).isTrue();
        assertThat(status(id)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT status FROM sagas WHERE saga_id=?", String.class, sagaId))
                .isEqualTo("COMPENSATING");
        assertThat(jdbc.queryForObject("SELECT completed_at IS NULL FROM sagas WHERE saga_id=?", Boolean.class, sagaId))
                .isTrue();
        assertThat(count("sagas")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_steps WHERE saga_id=? AND operation='REFUND'",
                Integer.class, sagaId)).isOne();
        String request = jdbc.queryForObject("SELECT request_payload::text FROM saga_steps "
                + "WHERE saga_id=? AND operation='REFUND'", String.class, sagaId);
        assertThat(request).contains("LATE_CAPTURE").doesNotContain("schemaVersion");
        assertThat(jdbc.queryForObject("SELECT idempotency_key FROM saga_steps WHERE saga_id=? AND operation='REFUND'",
                String.class, sagaId)).isEqualTo("payment:refund:" + id + ":PAY-LATE:v1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                Integer.class, id)).isOne();

        assertThat(machine.reopenLateCapture(id, late.id())).isFalse();
        assertThat(count("sagas")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_steps WHERE saga_id=? AND operation='REFUND'",
                Integer.class, sagaId)).isOne();

        jdbc.update("UPDATE saga_steps SET status='IN_PROGRESS',failure_class='TRANSIENT',attempt_count=5,"
                + "last_error='payment unavailable',next_attempt_at=clock_timestamp()-interval '1 second' "
                + "WHERE saga_id=? AND operation='REFUND'", sagaId);
        assertThat(compensationFailed(id)).isEqualTo(Transition.APPLIED);
        assertThat(status(id)).isEqualTo("EXPIRED");
        assertThat(retryCompensation(id)).isEqualTo(Transition.APPLIED);
        assertThat(status(id)).isEqualTo("EXPIRED");

        var refund = refundEvidence(id, "PAY-LATE", "REF-LATE");
        var owner = claim(id);
        var item = persistence.findOpenObligations(id).get(0);
        assertThat(persistence.closeObligation(id, owner.token(), owner.generation(), item.id(), refund.id())).isTrue();
        assertThat(machine.completeLateRefund(id, owner.token(), owner.generation())).isTrue();
        assertThat(jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", id)).isEqualTo(terminalOrder);
        assertThat(count("outbox_events")).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM sagas WHERE saga_id=?", String.class, sagaId))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT completed_at IS NOT NULL FROM sagas WHERE saga_id=?", Boolean.class, sagaId))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM saga_steps WHERE saga_id=? AND operation='REFUND'",
                String.class, sagaId)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND event_type='OrderConfirmed'",
                Integer.class, id)).isZero();
    }

    @Test
    void renewalReadsClockAfterLockAndNeverRevivesExpiredLease() throws Exception {
        String id = order(Instant.now().plusSeconds(300));
        var claim = persistence.initialClaim(id, Duration.ofSeconds(30)).orElseThrow();
        assertThat(persistence.initialClaim(id, Duration.ofSeconds(30))).isEmpty();
        assertThat(persistence.continueWithCurrentClaim(id, claim.token(), claim.generation())).contains(claim);
        var renewed = persistence.renewLease(id, claim.token(), claim.generation(), Duration.ofSeconds(45)).orElseThrow();
        assertThat(renewed.token()).isEqualTo(claim.token());
        assertThat(renewed.generation()).isEqualTo(claim.generation());
        assertThat(renewed.leaseUntil()).isAfter(claim.leaseUntil());

        var pool = Executors.newSingleThreadExecutor();
        try {
            var waiting = new CountDownLatch(1);
            var worker = new TransactionTemplate(transactions).execute(tx -> {
                // Make the expiry visible only after the worker has begun waiting.
                jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", id);
                jdbc.update("""
                        UPDATE sagas SET claimed_at=clock_timestamp()-interval '1 second',
                            lease_until=clock_timestamp()+interval '100 milliseconds' WHERE order_id=?
                        """, id);
                var result = pool.submit(() -> {
                    waiting.countDown();
                    return persistence.renewLease(id, claim.token(), claim.generation(), Duration.ofSeconds(30));
                });
                org.assertj.core.api.Assertions.assertThatCode(() -> {
                    assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                    jdbc.execute("SELECT pg_sleep(0.25)");
                }).doesNotThrowAnyException();
                assertThat(result.isDone()).isFalse();
                return result;
            });
            assertThat(worker.get(5, TimeUnit.SECONDS)).isEmpty();
        } finally {
            pool.shutdownNow();
        }

        assertThat(persistence.takeoverExpiredLease(id, claim.generation() - 1, Duration.ofSeconds(10))).isEmpty();
        var replacement = persistence.takeoverExpiredLease(id, claim.generation(), Duration.ofSeconds(10)).orElseThrow();
        assertThat(replacement.generation()).isEqualTo(claim.generation() + 1);
        assertThat(replacement.token()).isNotEqualTo(claim.token());
        assertThat(persistence.continueWithCurrentClaim(id, claim.token(), claim.generation())).isEmpty();
        assertThat(persistence.renewLease(id, claim.token(), claim.generation(), Duration.ofSeconds(30))).isEmpty();
    }

    @Test
    void canonicalAttemptsUseSeparateStepsAndRollbackDuplicateIdentity() {
        String id = order(Instant.now().plusSeconds(300));
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,status)
                VALUES ('customer-verified','customer','fixture','ACTIVE')
                """);
        jdbc.update("""
                UPDATE orders SET owner_principal_id='customer-verified', consent_status='VERIFIED',
                    payment_method='MOCK_ACCOUNT', payment_consent_at=clock_timestamp(),
                    payment_consent_reference='CONSENT-1', reservation_status='RESERVED', reservation_verified=true
                WHERE order_id=?
                """, id);
        jdbc.update("UPDATE payment_obligations SET owner_principal_id='customer-verified' WHERE order_id=?", id);
        var claim = persistence.initialClaim(id, Duration.ofSeconds(30)).orElseThrow();
        UUID obligation = persistence.findCurrentAttempt(id).orElseThrow().obligationId();
        UUID first = UUID.randomUUID();
        var firstIntent = intent("CAPTURE", "capture-a");
        assertThat(persistence.insertCaptureAttempt(id, claim.token(), claim.generation(),
                obligation, null, first, firstIntent)).isFalse();
        jdbc.update("UPDATE sagas SET forward_dispatch_open=true WHERE order_id=?", id);
        assertThat(persistence.insertCaptureAttempt(id, claim.token(), claim.generation(),
                obligation, null, first, firstIntent)).isFalse();
        inventoryEvidence(id, "RESERVE", "RESERVED", reservationId(id), "{}");
        assertThat(persistence.insertCaptureAttempt(id, claim.token(), claim.generation(),
                obligation, null, first, firstIntent)).isTrue();
        assertThat(persistence.insertCaptureAttempt(id, claim.token(), claim.generation(),
                obligation, first, UUID.randomUUID(), intent("CAPTURE", "too-early"))).isFalse();
        var failed = captureEvidence(id, first, "PAY-FIRST", "FAILED", null, null, true);
        assertThat(persistence.applyCaptureEvidence(id, claim.token(), claim.generation(), failed.id())).isTrue();
        var firstFinal = jdbc.queryForMap("SELECT * FROM payment_attempts WHERE attempt_id=?", first);
        assertThat(persistence.applyCaptureEvidence(id, claim.token(), claim.generation(), failed.id())).isTrue();
        assertThat(jdbc.queryForMap("SELECT * FROM payment_attempts WHERE attempt_id=?", first)).isEqualTo(firstFinal);
        assertThat(jdbc.queryForObject("SELECT capture_status FROM orders WHERE order_id=?", String.class, id))
                .isEqualTo("FAILED");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> persistence.insertCaptureAttempt(
                id, claim.token(), claim.generation(), obligation, first, UUID.randomUUID(), firstIntent))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().attemptId()).isEqualTo(first);

        UUID second = UUID.randomUUID();
        assertThat(persistence.insertCaptureAttempt(id, claim.token(), claim.generation(),
                obligation, first, second, intent("CAPTURE", "capture-b"))).isTrue();
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().attemptId()).isEqualTo(second);
        assertThat(jdbc.queryForMap("SELECT capture_status,capture_verified,payment_id FROM orders WHERE order_id=?", id))
                .containsEntry("capture_status", "NOT_STARTED").containsEntry("capture_verified", false)
                .containsEntry("payment_id", null);
        var started = captureEvidence(id, second, "PAY-SECOND", "IN_PROGRESS", new BigDecimal("100.00"), "VND", false);
        assertThat(persistence.applyCaptureEvidence(id, claim.token(), claim.generation(), started.id())).isTrue();
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().status()).isEqualTo("IN_PROGRESS");
        assertThat(jdbc.queryForMap("SELECT capture_status,capture_verified,payment_id FROM orders WHERE order_id=?", id))
                .containsEntry("capture_status", "IN_PROGRESS").containsEntry("capture_verified", false)
                .containsEntry("payment_id", "PAY-SECOND");
        var succeeded = captureEvidence(id, second, "PAY-SECOND", "SUCCEEDED", new BigDecimal("100.00"), "VND", false, "2");
        assertThat(persistence.applyCaptureEvidence(id, claim.token(), claim.generation(), succeeded.id())).isTrue();
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().status()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT successful_attempt_id FROM payment_obligations WHERE order_id=?", UUID.class, id))
                .isEqualTo(second);
        assertThat(jdbc.queryForMap("SELECT capture_status,capture_verified,payment_id FROM orders WHERE order_id=?", id))
                .containsEntry("capture_status", "SUCCEEDED").containsEntry("capture_verified", true)
                .containsEntry("payment_id", "PAY-SECOND");
        assertThat(persistence.applyCaptureEvidence(id, claim.token(), claim.generation(), started.id())).isFalse();
        assertThat(persistence.applyCaptureEvidence(id, claim.token(), claim.generation(), failed.id())).isFalse();
        assertThat(jdbc.queryForMap("SELECT * FROM payment_attempts WHERE attempt_id=?", first)).isEqualTo(firstFinal);
        assertThat(jdbc.queryForList("""
                SELECT idempotency_key FROM saga_steps WHERE operation='CAPTURE' ORDER BY idempotency_key
                """, String.class)).containsExactly("capture-a", "capture-b");
    }

    @Test
    void evidenceCanArriveAfterTakeoverButStaleClaimCannotCloseChecklist() {
        String id = order(Instant.now().plusSeconds(300));
        String resource = reservationId(id);
        var old = persistence.initialClaim(id, Duration.ofSeconds(30)).orElseThrow();
        var intent = intent("RELEASE", "release-a");
        assertThat(persistence.insertIntent(id, old.token(), old.generation(), intent)).isTrue();
        var obligation = new Obligation(UUID.randomUUID(), "INVENTORY_RELEASE", "inventory-service", resource);
        assertThat(persistence.openObligation(id, old.token(), old.generation(), obligation)).isTrue();
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, id);
        var current = persistence.takeoverExpiredLease(id, old.generation(), Duration.ofSeconds(30)).orElseThrow();
        var e = new Evidence(UUID.randomUUID(), intent.id(), intent.commandId(), null, resource,
                "inventory-service", "RELEASE", resource, "1", "RELEASED", "{}", intent.hash(),
                "b".repeat(64), "canonical-v1", null, null, null, Instant.now());
        assertThat(persistence.recordVerifiedEvidence(id, e)).isTrue();
        assertThat(persistence.recordVerifiedEvidence(id, e)).isFalse();
        var undo = fixtureIntent(id, "UNDO_COMMIT", "undo:" + id,
                "{\"reservationId\":\"" + resource + "\",\"commitId\":\"COMMIT-1\"}");
        var wrong = storeEvidence(id, new Evidence(UUID.randomUUID(), undo.id(), undo.commandId(), null, resource,
                "inventory-service", "UNDO_COMMIT", resource, "1", "RELEASED", "{\"commitId\":\"COMMIT-1\"}",
                undo.hash(), "e".repeat(64), "canonical-v1", null, null, null, Instant.now()));
        assertThat(persistence.closeObligation(id, current.token(), current.generation(), obligation.id(), wrong.id()))
                .isFalse();
        var wrongType = new Obligation(UUID.randomUUID(), "INVENTORY_UNDO_COMMIT", "inventory-service", resource);
        assertThat(persistence.openObligation(id, current.token(), current.generation(), wrongType)).isTrue();
        assertThat(persistence.closeObligation(id, current.token(), current.generation(), wrongType.id(), e.id()))
                .isFalse();
        assertThat(persistence.closeObligation(id, current.token(), current.generation(), wrongType.id(), wrong.id()))
                .isFalse();
        commitInventory(id);
        assertThat(persistence.closeObligation(id, current.token(), current.generation(), wrongType.id(), wrong.id()))
                .isTrue();
        assertThat(persistence.closeObligation(id, old.token(), old.generation(), obligation.id(), e.id())).isFalse();
        assertThat(persistence.findOpenObligations(id)).containsExactly(obligation);
        assertThat(persistence.closeObligation(id, current.token(), current.generation(), obligation.id(), e.id())).isTrue();
        assertThat(persistence.findOpenObligations(id)).isEmpty();
        assertThat(persistence.insertIntent(id, old.token(), old.generation(), intent("RELEASE", "stale"))).isFalse();
    }

    @Test
    void failedSagaClaimRollsBackOrderAndInProgressNeedsReconciliation() {
        String id = order(Instant.now().minusSeconds(1));
        recordCapture(id, id, "CAPTURE-IN-FLIGHT", "IN_PROGRESS", false, null, null);
        var originalClaim = currentClaim(id);
        jdbc.execute("""
                CREATE FUNCTION reject_expiry_branch() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'expiry branch write failed'; END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_expiry_branch BEFORE UPDATE OF branch ON sagas
                FOR EACH ROW EXECUTE FUNCTION reject_expiry_branch()
                """);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> claimExpired(id))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(status(id)).isEqualTo("PENDING");
            assertThat(currentClaim(id)).isEqualTo(originalClaim);
            assertThat(sagaBranch(id)).isEqualTo("SUCCESS");
        } finally {
            jdbc.execute("DROP TRIGGER reject_expiry_branch ON sagas");
            jdbc.execute("DROP FUNCTION reject_expiry_branch()");
        }
        var token = claimExpired(id);
        assertThat(token).isNotNull();
        assertThat(sagaStatus(id)).isEqualTo("RECONCILING");
        var owner = currentClaim(id).orElseThrow();
        var cancel = fixtureIntent(id, "CANCEL", "cancel-in-progress", "{\"orderId\":\"" + id + "\"}");
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, cancel.id());
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                sagas.insertAttempt(step, "SEND", token, owner.generation()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no current dispatch right");
        assertThat(expire(id, token)).isEqualTo(Transition.REJECTED);
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    void legacyIntentCannotBecomeDispatchCandidateByClaimingSaga() {
        String id = order(Instant.now().plusSeconds(300));
        var step = compensationStep(id, "RELEASE", "IN_PROGRESS", 0, Instant.now().minusSeconds(1));
        assertThat(persistence.initialClaim(id, Duration.ofSeconds(30))).isPresent();
        assertThat(jdbc.queryForObject("""
                SELECT i.status FROM saga_intents i JOIN saga_steps st ON st.intent_id=i.intent_id
                WHERE st.step_id=?
                """, String.class, step)).isEqualTo("LEGACY_UNVERIFIED");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("""
                UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_authorized_at=clock_timestamp()
                WHERE intent_id=(SELECT intent_id FROM saga_steps WHERE step_id=?)
                """, step)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(sagas.findRetryable(10)).isEmpty();
    }

    @Test
    void expiredHolderCredentialsCannotClaimButIndependentWorkerCan() {
        String id = order(databaseNow().minusSeconds(30));
        var holder = claim(id);
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, id);
        var expired = currentClaim(id).orElseThrow();
        assertThat(machine.claimExpired(id, holder.token(), holder.generation())).isNull();
        assertThat(currentClaim(id)).contains(expired);
        assertThat(status(id)).isEqualTo("PENDING");

        var token = machine.claimExpired(id);
        assertThat(token).isNotNull().isNotEqualTo(holder.token());
        assertThat(currentClaim(id)).hasValueSatisfying(claim ->
                assertThat(claim.generation()).isEqualTo(holder.generation() + 1));
        assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
    }

    @Test
    void projectionCannotConfirmAndMismatchedCaptureEvidenceCannotAdvanceAttempt() {
        String id = order(Instant.now().plusSeconds(300));
        var owner = claim(id);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                machine.recordReservation(id, owner.token(), owner.generation(), "COMMITTED", true, null))
                .isInstanceOf(IllegalStateException.class);
        machine.recordCapture(id, owner.token(), owner.generation(), id, "PAY-test", "SUCCEEDED",
                true, new BigDecimal("100.00"), "VND");
        assertThat(machine.confirm(id, owner.token(), owner.generation())).isEqualTo(Transition.REJECTED);
        var attempt = fixtureAttempt(id);
        var wrong = captureEvidence(id, attempt, "PAY-test", "SUCCEEDED", new BigDecimal("99.00"), "VND", false);
        assertThat(persistence.applyCaptureEvidence(id, owner.token(), owner.generation(), wrong.id())).isFalse();
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().status()).isEqualTo("NOT_STARTED");
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    void confirmedTransitionUsesEvidenceAppliedByCurrentClaim() {
        String id = order(Instant.now().plusSeconds(300));
        var owner = claim(id);
        var attempt = fixtureAttempt(id);
        var evidence = captureEvidence(id, attempt, "PAY-test", "SUCCEEDED", new BigDecimal("100.00"), "VND", false);
        assertThat(persistence.applyCaptureEvidence(id, UUID.randomUUID(), owner.generation(), evidence.id())).isFalse();
        assertThat(persistence.applyCaptureEvidence(id, owner.token(), owner.generation(), evidence.id())).isTrue();
        var command = commitInventory(id);
        assertThat(machine.confirm(id, owner.token(), owner.generation() - 1)).isEqualTo(Transition.REJECTED);
        assertThat(machine.confirm(id, owner.token(), owner.generation())).isEqualTo(Transition.APPLIED);
        assertThat(jdbc.queryForObject("SELECT command_id FROM outbox_events WHERE order_id=?", UUID.class, id))
                .isEqualTo(command.commandId());
        assertEvent(id, "OrderConfirmed", "CONFIRMED", "confirmedAt", null);
    }

    @Test
    void noEffectForCurrentCaptureAllowsCompensationSendAndExpiryWithoutInventingPaymentFailure() {
        String id = order(Instant.now().minusSeconds(1));
        var holder = claim(id);
        UUID attempt = fixtureAttempt(id);
        jdbc.update("UPDATE payment_attempts SET status='UNKNOWN' WHERE attempt_id=?", attempt);
        var captureClosure = new Obligation(UUID.randomUUID(), "CAPTURE_CLOSURE", "payment-service", attempt.toString());
        assertThat(persistence.openObligation(id, holder.token(), holder.generation(), captureClosure)).isTrue();
        var linked = jdbc.queryForMap("SELECT intent_id,command_id,payload_hash FROM payment_attempts WHERE attempt_id=?", attempt);
        UUID command = (UUID) linked.get("command_id");
        var unresolved = new Evidence(UUID.randomUUID(), (UUID) linked.get("intent_id"), command, attempt, null,
                "payment-service", "CAPTURE", attempt.toString(), "1", "EFFECT_UNRESOLVED", "{}",
                linked.get("payload_hash").toString(), "f".repeat(64), "canonical-v1", null, null, null, Instant.now());
        String key = "closure:payment-service:CAPTURE:" + command + ":" + attempt + ":v1";
        assertThat(persistence.recordClosureEvidence(id, unresolved,
                new ClosureJournal("CLOSURE-1", key, holder.generation(), null, null))).isTrue();
        assertThat(persistence.closeObligation(id, holder.token(), holder.generation(), captureClosure.id(), unresolved.id())).isFalse();
        assertThat(claimExpired(id)).isNull();
        var proof = new Evidence(UUID.randomUUID(), (UUID) linked.get("intent_id"), command,
                attempt, null, "payment-service", "CAPTURE", attempt.toString(), "2", "NO_EFFECT", "{}",
                linked.get("payload_hash").toString(), "e".repeat(64), "canonical-v1", null, null, null, Instant.now());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> persistence.recordVerifiedEvidence(id, proof))
                .isInstanceOf(IllegalArgumentException.class);
        Instant closedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> persistence.recordClosureEvidence(id, proof,
                new ClosureJournal("CLOSURE-1", key + "-wrong", holder.generation(), closedAt, null)))
                .isInstanceOf(IllegalArgumentException.class);
        var journal = new ClosureJournal("CLOSURE-1", key, holder.generation(), closedAt, null);
        assertThat(persistence.recordClosureEvidence(id, proof, journal)).isTrue();
        com.example.orderworkflow.order.DownstreamClosureFixture.observe(jdbc, proof.id());
        assertThat(persistence.recordClosureEvidence(id, proof, journal)).isFalse();
        var expiry = machine.claimExpired(id, holder.token(), holder.generation());
        assertThat(expiry).isNotNull();
        var token = expiry.token();
        assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
        assertThat(sagaStatus(id)).isEqualTo("COMPENSATING");

        var cancel = fixtureIntent(id, "CANCEL", "fixture:" + id + ":CANCEL:" + id,
                "{\"orderId\":\"" + id + "\"}");
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, cancel.id());
        assertThat(sagas.insertAttempt(step, "SEND", token, expiry.generation())).isNotNull();
        recordReservation(id, "NOT_CREATED", true, null);
        assertThat(expire(id, token)).isEqualTo(Transition.REJECTED);
        assertThat(persistence.closeObligation(id, token, expiry.generation(), captureClosure.id(), proof.id())).isTrue();
        assertThat(expire(id, token)).isEqualTo(Transition.APPLIED);
        assertThat(persistence.findCurrentAttempt(id).orElseThrow().status()).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT debit_evidence FROM payment_attempts WHERE attempt_id=?", String.class, attempt))
                .isNull();
        assertEvent(id, "OrderExpired", "EXPIRED", "expiredAt", null);
    }

    @Test
    void committedProjectionAndExpiryRequireUndoForTheMatchingCommit() {
        String id = order(Instant.now().plusSeconds(300));
        var holder = claim(id);
        recordReservation(id, "RESERVED", true, null);
        var commit = commitInventory(id);
        assertThat(machine.applyReservationEvidence(id, holder.token(), holder.generation(), commit.id())).isTrue();
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", id);
        var expiry = machine.claimExpired(id, holder.token(), holder.generation());
        assertThat(expiry).isNotNull();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recordReservation(id, "RELEASED", true, null));
        var release = inventoryEvidence(id, "RELEASE", "RELEASED", reservationId(id), "{}");
        assertThat(machine.applyReservationEvidence(id, expiry.token(), expiry.generation(), release.id())).isFalse();
        inventoryEvidence(id, "CANCEL", "CANCELLATION_RECORDED", id, "{\"reservationStatus\":\"RELEASED\"}");

        var wrong = undoEvidence(id, "COMMIT-OTHER");
        assertThat(machine.applyReservationEvidence(id, expiry.token(), expiry.generation(), wrong.id())).isFalse();
        assertThat(machine.expire(id, expiry.token(), expiry.generation())).isEqualTo(Transition.REJECTED);
        assertThat(jdbc.queryForObject("SELECT reservation_status FROM orders WHERE order_id=?", String.class, id))
                .isEqualTo("COMMITTED");

        var correct = undoEvidence(id, "COMMIT-1");
        assertThat(machine.applyReservationEvidence(id, expiry.token(), expiry.generation(), correct.id())).isTrue();
        assertThat(jdbc.queryForObject("SELECT reservation_status FROM orders WHERE order_id=?", String.class, id))
                .isEqualTo("RELEASED");
        assertThat(machine.expire(id, expiry.token(), expiry.generation())).isEqualTo(Transition.APPLIED);
        assertEvent(id, "OrderExpired", "EXPIRED", "expiredAt", null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMMIT-1", "COMMIT-OTHER", ""})
    void lateCommitAfterTtlRequiresMatchingUndoAndRefund(String undoCommitId) {
        String id = order(Instant.now().plusSeconds(300));
        var holder = claim(id);
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-1", "SUCCEEDED", true, new BigDecimal("100.00"), "VND");

        String reservation = reservationId(id);
        var intent = fixtureIntent(id, "COMMIT", "fixture:" + id + ":COMMIT:" + reservation,
                "{\"orderId\":\"%s\",\"reservationId\":\"%s\"}".formatted(id, reservation));
        jdbc.update("INSERT INTO users(principal_id,status) VALUES ('TEST-OWNER','LEGACY_PENDING') ON CONFLICT DO NOTHING");
        jdbc.update("""
                UPDATE orders SET owner_principal_id='TEST-OWNER',consent_status='VERIFIED',
                    payment_method='MOCK_ACCOUNT',payment_consent_at=clock_timestamp(),payment_consent_reference='test-consent'
                WHERE order_id=?
                """, id);
        jdbc.update("UPDATE sagas SET forward_dispatch_open=true WHERE order_id=?", id);
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intent.id());
        assertThat(sagas.insertAttempt(step, "SEND", holder.token(), holder.generation())).isNotNull();
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", id);
        var expiry = machine.claimExpired(id, holder.token(), holder.generation());
        assertThat(expiry).isNotNull();
        assertThat(status(id)).isEqualTo("EXPIRING");
        assertThat(machine.expire(id, expiry.token(), expiry.generation())).isEqualTo(Transition.REJECTED);

        var commit = commitInventory(id);
        assertThat(commit.intentId()).isEqualTo(intent.id());
        assertThat(machine.applyReservationEvidence(id, holder.token(), holder.generation(), commit.id())).isFalse();
        assertThat(machine.applyReservationEvidence(id, expiry.token(), expiry.generation(), commit.id())).isTrue();
        assertThat(jdbc.queryForMap("SELECT reservation_status,reservation_verified FROM orders WHERE order_id=?", id))
                .containsEntry("reservation_status", "COMMITTED").containsEntry("reservation_verified", true);
        assertThat(sagaBranch(id)).isEqualTo("EXPIRY");
        assertThat(jdbc.queryForObject("SELECT forward_dispatch_open FROM sagas WHERE order_id=?", Boolean.class, id))
                .isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                sagas.insertAttempt(step, "SEND", holder.token(), holder.generation()))
                .hasMessageContaining("Stale Saga claim");
        assertThatThrownBy(() -> sagas.insertAttempt(step, "SEND", expiry.token(), expiry.generation()))
                .hasMessageContaining("no current dispatch right");
        assertThat(confirm(id)).isEqualTo(Transition.REJECTED);

        boolean matchingUndo = "COMMIT-1".equals(undoCommitId);
        if (!undoCommitId.isEmpty()) {
            var undo = undoEvidence(id, undoCommitId);
            assertThat(machine.applyReservationEvidence(id, expiry.token(), expiry.generation(), undo.id()))
                    .isEqualTo(matchingUndo);
        }
        assertThat(machine.expire(id, expiry.token(), expiry.generation())).isEqualTo(Transition.REJECTED);
        recordRefund(id, "REF-1", "SUCCEEDED", true);
        assertThat(machine.expire(id, expiry.token(), expiry.generation())).isEqualTo(matchingUndo ? Transition.APPLIED : Transition.REJECTED);
        if (matchingUndo) {
            assertEvent(id, "OrderExpired", "EXPIRED", "expiredAt", null);
        } else {
            assertThat(status(id)).isEqualTo("EXPIRING");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
        }
    }

    private Evidence undoEvidence(String id, String commitId) {
        String reservation = reservationId(id);
        String body = "{\"reservationId\":\"%s\",\"commitId\":\"%s\"}".formatted(reservation, commitId);
        var intent = fixtureIntent(id, "UNDO_COMMIT", "undo:" + id + ":" + commitId, body);
        return storeEvidence(id, new Evidence(UUID.randomUUID(), intent.id(), intent.commandId(), null, reservation,
                "inventory-service", "UNDO_COMMIT", reservation, "COMMIT-1".equals(commitId) ? "2" : "1", "RELEASED",
                body, intent.hash(), "e".repeat(64), "canonical-v1", null, null, null, Instant.now()));
    }

    private SagaPersistenceRepository.Claim claim(String id) {
        return currentClaim(id).filter(c -> c.token() != null)
                .or(() -> persistence.initialClaim(id, Duration.ofSeconds(30)))
                .orElse(new SagaPersistenceRepository.Claim(null, -1, null));
    }

    private java.util.Optional<SagaPersistenceRepository.Claim> currentClaim(String id) {
        return jdbc.query("""
                SELECT claim_token,generation,lease_until FROM sagas WHERE order_id=?
                """, (rs, n) -> new SagaPersistenceRepository.Claim(rs.getObject(1, UUID.class), rs.getLong(2),
                rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant()), id).stream().findFirst();
    }

    private Transition confirm(String id) {
        var owner = claim(id);
        return machine.confirm(id, owner.token(), owner.generation());
    }

    private UUID claimExpired(String id) {
        var owner = currentClaim(id).filter(c -> c.token() != null);
        if (owner.isEmpty()) return machine.claimExpired(id);
        var holder = owner.orElseThrow();
        var expiry = machine.claimExpired(id, holder.token(), holder.generation());
        return expiry == null ? null : expiry.token();
    }

    private Transition expire(String id, UUID token) {
        return machine.expire(id, token, currentClaim(id).orElseThrow().generation());
    }

    private Transition fail(String id) {
        var owner = claim(id);
        return machine.fail(id, owner.token(), owner.generation());
    }

    private Transition startCompensation(String id, String reason) {
        var owner = claim(id);
        return machine.startCompensation(id, owner.token(), owner.generation(), reason);
    }

    private Transition compensationFailed(String id) {
        var owner = claim(id);
        return machine.compensationFailed(id, owner.token(), owner.generation());
    }

    private Transition retryCompensation(String id) {
        var owner = claim(id);
        return machine.retryCompensation(id, owner.token(), owner.generation());
    }

    private void recordReservation(String id, String state, boolean verified, String operation) {
        var owner = claim(id);
        machine.recordReservation(id, owner.token(), owner.generation(), state, verified, operation);
        if (!verified) return;
        switch (state) {
            case "RESERVED", "REJECTED" -> inventoryEvidence(id, "RESERVE", state, reservationId(id), "{}");
            case "RELEASED" -> inventoryEvidence(id, "RELEASE", state, reservationId(id), "{}");
            case "NOT_CREATED" -> inventoryEvidence(id, "CANCEL", "CANCELLATION_RECORDED", id,
                    "{\"reservationStatus\":\"NOT_CREATED\"}");
            default -> { }
        }
    }

    private void recordCapture(String id, String resultId, String paymentId, String status,
            boolean verified, BigDecimal amount, String currency) {
        var owner = claim(id);
        machine.recordCapture(id, owner.token(), owner.generation(), resultId, paymentId, status, verified, amount, currency);
        if (!verified || !java.util.Set.of("SUCCEEDED", "FAILED").contains(status)) return;
        UUID attempt = fixtureAttempt(id);
        jdbc.update("""
                UPDATE payment_attempts SET status=?,payment_id=?,debit_evidence=?,final_at=clock_timestamp()
                WHERE attempt_id=?
                """, status, paymentId, "SUCCEEDED".equals(status) ? "POSTED" : "NO_DEBIT", attempt);
        if ("SUCCEEDED".equals(status)) {
            jdbc.update("UPDATE payment_obligations SET successful_attempt_id=? WHERE order_id=?", attempt, id);
        }
        captureEvidence(id, attempt, paymentId, status, amount, currency, false);
    }

    private void recordRefund(String id, String refundId, String status, boolean verified) {
        var owner = claim(id);
        machine.recordRefund(id, owner.token(), owner.generation(), refundId, status, verified);
        if (!verified || !"SUCCEEDED".equals(status)) return;
        String payment = jdbc.query("""
                SELECT a.payment_id FROM payment_attempts a JOIN payment_obligations p ON p.current_attempt_id=a.attempt_id
                WHERE p.order_id=?
                """, (rs, n) -> rs.getString(1), id).stream().findFirst().orElse(null);
        if (payment != null) refundEvidence(id, payment, refundId);
    }

    private String reservationId(String orderId) {
        return jdbc.queryForObject("SELECT reservation_id FROM orders WHERE order_id=?", String.class, orderId);
    }

    private Evidence commitInventory(String orderId) {
        return inventoryEvidence(orderId, "COMMIT", "COMMITTED", reservationId(orderId), "{\"commitId\":\"COMMIT-1\"}");
    }

    private Intent fixtureIntent(String orderId, String operation, String key) {
        return fixtureIntent(orderId, operation, key, "{}");
    }

    private Intent fixtureIntent(String orderId, String operation, String key, String payload) {
        return jdbc.query("""
                SELECT intent_id,operation,command_id,idempotency_key,request_payload,payload_hash,hash_schema_version
                FROM saga_intents WHERE idempotency_key=?
                """, (rs, n) -> new Intent(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)), key).stream().findFirst().orElseGet(() -> {
                    var command = new Intent(UUID.randomUUID(), operation, UUID.randomUUID(), key,
                            payload, "a".repeat(64), "canonical-v1");
                    var owner = claim(orderId);
                    assertThat(persistence.insertIntent(orderId, owner.token(), owner.generation(), command)).isTrue();
                    return command;
                });
    }

    private UUID fixtureAttempt(String id) {
        var current = persistence.findCurrentAttempt(id).orElseThrow();
        if (current.attemptId() != null) return current.attemptId();
        var attempt = UUID.randomUUID();
        var command = intent("CAPTURE", "fixture-capture:" + id);
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                    saga_payload,payload_hash,hash_schema_version,issued_generation,status)
                SELECT ?,saga_id,'CAPTURE',?,?,'{}','{}',?,'canonical-v1',generation,'AUTHORIZED'
                FROM sagas WHERE order_id=?
                """, command.id(), command.commandId(), command.key(), command.hash(), id);
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency)
                VALUES (?,?,1,?,?,?,?,'canonical-v1',100.00,'VND')
                """, attempt, current.obligationId(), command.commandId(), command.id(), command.key(), command.hash());
        jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, command.id());
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=? WHERE order_id=?", attempt, id);
        return attempt;
    }

    private Evidence inventoryEvidence(String id, String operation, String status, String resource, String body) {
        var i = fixtureIntent(id, operation, "fixture:" + id + ":" + operation + ":" + resource,
                "{\"reservationId\":\"" + resource + "\"}");
        return storeEvidence(id, new Evidence(UUID.randomUUID(), i.id(), i.commandId(), null, resource,
                "inventory-service", operation, resource, "1", status, body, i.hash(), "b".repeat(64),
                "canonical-v1", null, null, null, Instant.now()));
    }

    private Evidence captureEvidence(String id, UUID attempt, String payment, String status,
            BigDecimal amount, String currency, boolean retryable) {
        return captureEvidence(id, attempt, payment, status, amount, currency, retryable, "1");
    }

    private Evidence captureEvidence(String id, UUID attempt, String payment, String status,
            BigDecimal amount, String currency, boolean retryable, String version) {
        var intentId = jdbc.queryForObject("SELECT intent_id FROM payment_attempts WHERE attempt_id=?", UUID.class, attempt);
        var commandId = jdbc.queryForObject("SELECT command_id FROM payment_attempts WHERE attempt_id=?", UUID.class, attempt);
        String hash = jdbc.queryForObject("SELECT payload_hash FROM payment_attempts WHERE attempt_id=?", String.class, attempt);
        String debit = switch (status) {
            case "SUCCEEDED" -> "\"POSTED\"";
            case "FAILED" -> "\"NO_DEBIT\"";
            default -> "null";
        };
        String body = "{\"debitEvidence\":%s,\"retryable\":%s,\"paymentId\":\"%s\"}".formatted(debit, retryable, payment);
        return storeEvidence(id, new Evidence(UUID.randomUUID(), intentId, commandId, attempt, payment,
                "payment-service", "CAPTURE", attempt.toString(), version, status, body, hash, "c".repeat(64),
                "canonical-v1", null, amount, currency, Instant.now()));
    }

    private Evidence refundEvidence(String id, String payment, String refund) {
        String key = "payment:refund:" + id + ":" + payment + ":v1";
        var i = jdbc.query("""
                SELECT intent_id,operation,command_id,idempotency_key,request_payload,payload_hash,hash_schema_version
                FROM saga_intents WHERE idempotency_key=?
                """, (rs, n) -> new Intent(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)), key).stream().findFirst().orElseGet(() -> {
                    UUID intentId = UUID.randomUUID();
                    UUID commandId = UUID.randomUUID();
                    String payload = ("{\"commandId\":\"%s\",\"intentId\":\"%s\",\"operation\":\"REFUND\","
                            + "\"orderId\":\"%s\",\"paymentId\":\"%s\",\"reason\":\"ORDER_FAILED\"}")
                            .formatted(commandId, intentId, id, payment);
                    var command = new Intent(intentId, "REFUND", commandId, key, payload,
                            "a".repeat(64), "canonical-v1");
                    var owner = claim(id);
                    assertThat(persistence.insertIntent(id, owner.token(), owner.generation(), command)).isTrue();
                    return command;
                });
        UUID attempt = jdbc.queryForObject("""
                SELECT successful_attempt_id FROM payment_obligations WHERE order_id=?
                """, UUID.class, id);
        String body = "{\"paymentId\":\"%s\",\"refundId\":\"%s\"}".formatted(payment, refund);
        return storeEvidence(id, new Evidence(UUID.randomUUID(), i.id(), i.commandId(), attempt, payment,
                "payment-service", "REFUND", refund, "1", "SUCCEEDED", body, i.hash(), "d".repeat(64),
                "canonical-v1", null, new BigDecimal("100.00"), "VND", Instant.now()));
    }

    private Evidence storeEvidence(String id, Evidence evidence) {
        var existing = jdbc.query("SELECT evidence_id FROM verified_evidence WHERE intent_id=? AND evidence_version=?",
                (rs, n) -> rs.getObject(1, UUID.class), evidence.intentId(), evidence.version());
        if (existing.isEmpty()) assertThat(persistence.recordVerifiedEvidence(id, evidence)).isTrue();
        return evidence;
    }

    private static Intent intent(String operation, String key) {
        return new Intent(UUID.randomUUID(), operation, UUID.randomUUID(), key, "{}", "a".repeat(64), "canonical-v1");
    }

    private String confirmedOrderWithOutbox() {
        String id = order(Instant.now().plusSeconds(300));
        recordReservation(id, "RESERVED", true, null);
        recordCapture(id, id, "PAY-" + id, "SUCCEEDED", true, new BigDecimal("100.00"), "VND");
        commitInventory(id);
        assertThat(confirm(id)).isEqualTo(Transition.APPLIED);
        return id;
    }

    private String order(Instant expiry) {
        String id = "ORD-" + UUID.randomUUID().toString().replace("-", "");
        Instant created = expiry.minusSeconds(900);
        jdbc.update("INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,"
                + "correlation_id,created_at,updated_at,expire_at) VALUES (?,?,?,?,100.00,'VND',?,?,?,?,?)",
                id, "CUSTOMER-1", "CLIENT-1", "STORE-1", "RES-" + id.substring(4), "corr",
                Timestamp.from(created), Timestamp.from(created), Timestamp.from(expiry));
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch,current_operation) VALUES (?,?,'RUNNING','SUCCESS','RESERVE')",
                UUID.randomUUID(), id);
        return id;
    }

    private String compensatingOrder() {
        String id = order(Instant.now().plusSeconds(300));
        recordCapture(id, id, "PAY-" + id, "FAILED", true, null, null);
        assertThat(startCompensation(id, "PAYMENT_FAILED")).isEqualTo(Transition.APPLIED);
        return id;
    }

    private UUID compensationStep(String orderId, String operation, String status, int attempts, Instant nextAttempt) {
        String failureClass = "IN_PROGRESS".equals(status) ? "NONE"
                : "FAILED".equals(status) ? "BUSINESS" : "NONE";
        return compensationStep(orderId, operation, status, failureClass, attempts, nextAttempt);
    }

    private UUID compensationStep(String orderId, String operation, String status, String failureClass,
            int attempts, Instant nextAttempt) {
        UUID saga = jdbc.queryForObject("SELECT saga_id FROM sagas WHERE order_id=?", UUID.class, orderId);
        UUID step = UUID.randomUUID();
        String body = "{\"orderId\":\"" + orderId + "\"}";
        jdbc.update("INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,idempotency_key,"
                + "saga_payload,request_payload,payload_hash,status,failure_class,attempt_count,next_attempt_at,last_error,completed_at) "
                + "VALUES (?,?,?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),"
                + "encode(sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')),'hex'),?,?,?,?,?,"
                + "CASE WHEN ? IN ('SUCCEEDED','FAILED') THEN clock_timestamp() END)",
                step, saga, operation, UUID.randomUUID(), "corr", operation.toLowerCase() + ":" + orderId,
                body, body, body, status, failureClass, attempts, Timestamp.from(nextAttempt),
                "NONE".equals(failureClass) ? null : "simulated " + failureClass.toLowerCase(), status);
        return step;
    }

    private String status(String id) { return jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, id); }
    private String sagaStatus(String id) { return jdbc.queryForObject("SELECT status FROM sagas WHERE order_id=?", String.class, id); }
    private String sagaBranch(String id) { return jdbc.queryForObject("SELECT branch FROM sagas WHERE order_id=?", String.class, id); }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }

    private void assertEvent(String orderId, String eventType, String expectedStatus,
            String timestampField, String reasonCode) {
        var row = jdbc.queryForMap("SELECT event_id,command_id,correlation_id,schema_version,event_type,"
                + "occurred_at,producer,payload::text payload,aggregate_version,envelope::text envelope,"
                + "exchange_name,routing_key,payload_hash FROM outbox_events "
                + "WHERE aggregate_id=? AND event_type=?", orderId, eventType);
        assertThat(row.get("event_id")).isInstanceOf(UUID.class);
        assertThat(row).containsKey("command_id");
        assertThat(row.get("correlation_id")).isEqualTo("corr");
        assertThat(row.get("schema_version")).isEqualTo(1);
        assertThat(row.get("event_type")).isEqualTo(eventType);
        assertThat(row.get("producer")).isEqualTo("order-service");
        try {
            var payload = json.readTree((String) row.get("payload"));
            var envelope = json.readTree((String) row.get("envelope"));
            assertThat(envelope.get("payload")).isEqualTo(payload);
            assertThat(envelope.get("eventId").asText()).isEqualTo(row.get("event_id").toString());
            assertThat(envelope.get("aggregateId").asText()).isEqualTo(orderId);
            assertThat(envelope.get("commandId").asText()).isEqualTo(row.get("command_id").toString());
            assertThat(envelope.get("aggregateVersion").asLong())
                    .isEqualTo(jdbc.queryForObject("SELECT version FROM orders WHERE order_id=?", Long.class, orderId));
            assertThat(envelope.get("aggregateVersion").asLong()).isEqualTo((Long) row.get("aggregate_version"));
            assertThat(envelope.get("occurredAt").asText()).isEqualTo(payload.get(timestampField).asText());
            assertThat(row.get("exchange_name")).isEqualTo("row.events.v1");
            assertThat(row.get("routing_key")).isEqualTo("order." + expectedStatus.toLowerCase(java.util.Locale.ROOT) + ".v1");
            var sorted = new java.util.TreeMap<String, String>();
            payload.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), entry.getValue().asText()));
            String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsBytes(sorted)));
            assertThat(envelope.get("payloadHash").asText()).isEqualTo(hash);
            assertThat(row.get("payload_hash")).isEqualTo(hash);
            assertThat(payload.get("orderId").asText()).isEqualTo(orderId);
            assertThat(payload.get("status").asText()).isEqualTo(expectedStatus);
            assertThat(Instant.parse(payload.get(timestampField).asText()))
                    .isEqualTo(((Timestamp) row.get("occurred_at")).toInstant());
            if (reasonCode == null) assertThat(payload.has("reasonCode")).isFalse();
            else assertThat(payload.get("reasonCode").asText()).isEqualTo(reasonCode);
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }
}
