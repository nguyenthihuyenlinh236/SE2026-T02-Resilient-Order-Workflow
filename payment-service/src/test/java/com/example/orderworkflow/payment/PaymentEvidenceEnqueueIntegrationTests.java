package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Action;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Failure;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.PostDisposition;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Queue;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalCaptureService;
import com.example.orderworkflow.payment.service.PaymentException;
import com.example.orderworkflow.payment.service.PaymentOrderGateClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

class PaymentEvidenceEnqueueIntegrationTests {
    private static PostgreSQLContainer<?> postgres;
    private static String url;
    private static String username;
    private static String password;

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactions;
    private PaymentWriteModeRepository mode;
    private PaymentOrderGateClient gate;
    private String schema;

    @BeforeAll
    static void connect() {
        url = System.getenv("PAYMENT_FIXTURE_JDBC");
        if (url != null) {
            username = System.getenv("PAYMENT_FIXTURE_USER");
            password = System.getenv().getOrDefault("PGPASSWORD", "");
            return;
        }
        postgres = new PostgreSQLContainer<>("postgres:16");
        postgres.start();
        url = postgres.getJdbcUrl();
        username = postgres.getUsername();
        password = postgres.getPassword();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void setUp() {
        schema = "enqueue_" + UUID.randomUUID().toString().replace("-", "");
        var database = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                username, password);
        Flyway.configure().dataSource(database).defaultSchema(schema).load().migrate();
        jdbc = new JdbcTemplate(database);
        transactions = new DataSourceTransactionManager(database);
        mode = new PaymentWriteModeRepository(jdbc);
        new TransactionTemplate(transactions).executeWithoutResult(status -> mode.cutOverToCanonical());
        gate = mock(PaymentOrderGateClient.class);
    }

    @AfterEach
    void dropFixtureSchema() {
        if (jdbc != null) jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test
    void ownerClosureCommitsProofAndTombstoneThenReplaysWithoutAnotherGate() {
        var command = command();
        var binding = closureBinding(command);
        var accepted = new PaymentOrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), Instant.now(), command.generation());
        org.mockito.Mockito.when(gate.requireCaptureClosureAccepted(any(), any(), any(), any(), any(), any(),
                any(), org.mockito.ArgumentMatchers.anyLong(), any())).thenReturn(accepted);
        var owner = closureOwner();
        var first = owner.close(binding, command.claimToken(), command.generation(), command.correlationId());
        assertThat(first.path("status").asText()).isEqualTo("NO_EFFECT");
        var effects = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        assertThat(effects.findExactProof(command.intentId(), BigInteger.ONE, "CAPTURE", command.commandId()))
                .contains(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM closure_tombstones", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_decisions", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isZero();
        assertThat(owner.close(binding, UUID.randomUUID(), command.generation()+1, command.correlationId())).isEqualTo(first);
        verify(gate).requireCaptureClosureAccepted(any(), any(), any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyLong(), any());
        verifyNoMoreInteractions(gate);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownerClosureRollsBackAllLocalWritesOnGateOrProofFailure(boolean failProof) {
        var command = command();
        var binding = closureBinding(command);
        if (failProof) {
            org.mockito.Mockito.when(gate.requireCaptureClosureAccepted(any(), any(), any(), any(), any(), any(),
                    any(), org.mockito.ArgumentMatchers.anyLong(), any()))
                    .thenReturn(new PaymentOrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID(),
                            UUID.randomUUID(), Instant.now(), command.generation()));
            jdbc.execute("ALTER TABLE payment_closure_proof_history ADD CONSTRAINT reject_fixture CHECK (false)");
        } else {
            org.mockito.Mockito.when(gate.requireCaptureClosureAccepted(any(), any(), any(), any(), any(), any(),
                    any(), org.mockito.ArgumentMatchers.anyLong(), any()))
                    .thenThrow(new PaymentException(503, "SERVICE_UNAVAILABLE", "Lost ACCEPTED fixture"));
        }
        assertThatThrownBy(() -> closureOwner().close(binding, command.claimToken(), command.generation(),
                command.correlationId())).isInstanceOf(RuntimeException.class);
        // Fresh connections after the owner transaction has rolled back.
        for (String table : List.of("payment_obligations", "payment_closure_bindings", "closure_journal",
                "closure_tombstones", "payment_closure_proof_history", "payment_closure_decisions", "payment_proof_versions")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }

    private com.example.orderworkflow.payment.repository.PaymentClosureBindings.Binding closureBinding(CanonicalCaptureCommand c) {
        return new com.example.orderworkflow.payment.repository.PaymentClosureBindings.Binding(
                "CLOSE-1", UUID.randomUUID(), UUID.randomUUID(), c.intentId(), c.commandId(), c.orderId(),
                c.obligationId(), c.attemptId(), c.ownerPrincipalId(), c.idempotencyKey(),
                "closure:payment-service:CAPTURE:" + c.commandId() + ":" + c.attemptId() + ":v1",
                c.payloadHash(), "c".repeat(64));
    }

    private com.example.orderworkflow.payment.service.PaymentCaptureClosureService closureOwner() {
        var bindings = new com.example.orderworkflow.payment.repository.PaymentClosureBindings(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);
        var store = new com.example.orderworkflow.payment.repository.PaymentClosureStore(jdbc, bindings);
        return transactional(new com.example.orderworkflow.payment.service.PaymentCaptureClosureService(
                jdbc, effects, bindings, store, gate),
                com.example.orderworkflow.payment.service.PaymentCaptureClosureService.class);
    }

    @Test
    void closureGetRejectsIncompleteSnapshotAndWrongLookupDoesNotExposeIt() {
        var command = command();
        jdbc.update("""
                INSERT INTO payment_closure_proof_history
                    (intent_id,command_id,attempt_id,resource_version,evidence_id,snapshot)
                VALUES (?,?,?,1,?,'{"status":"EFFECT_UNRESOLVED"}'::jsonb)
                """, command.intentId(), command.commandId(), command.attemptId(), UUID.randomUUID().toString());
        var effects = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        assertThat(effects.findExactProof(command.intentId(), BigInteger.ONE, "CAPTURE", UUID.randomUUID())).isEmpty();
        assertThatThrownBy(() -> effects.findExactProof(command.intentId(), BigInteger.ONE, "CAPTURE", command.commandId()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_proof_history", Integer.class)).isOne();
        verifyNoInteractions(gate);
    }

    @Test
    void preAttemptClosureVersionMakesCaptureUseVersionTwoForGetAndDelivery() {
        seedAccount(175);
        var command = command();
        // Storage fixture only. Owner journal/Gate binding is covered by the future runtime cohort.
        String closureSnapshot = "{\"status\":\"EFFECT_UNRESOLVED\"}";
        jdbc.update("""
                INSERT INTO payment_closure_proof_history
                    (intent_id,command_id,attempt_id,resource_version,evidence_id,snapshot)
                VALUES (?,?,?,1,?,CAST(? AS jsonb))
                """, command.intentId(), command.commandId(), command.attemptId(),
                UUID.randomUUID().toString(), closureSnapshot);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isZero();
        var before = jdbc.queryForMap("SELECT * FROM payment_closure_proof_history");
        var capture = service(true, cohort(command));
        capture.captureWithGate(command, grant(command));
        var claim = deliveryClaims().claimNext(Queue.DUE).orElseThrow();
        var effects = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        var envelope = effects.findDeliveryEnvelope(claim).orElseThrow();
        assertThat(envelope.path("resourceVersion").bigIntegerValue()).isEqualTo(BigInteger.TWO);
        var proof = effects.findCaptureProof(command.intentId(), BigInteger.TWO, "CAPTURE", command.commandId())
                .orElseThrow().deepCopy();
        ((ObjectNode) proof).remove(List.of("commandKey", "result", "closure", "tombstone"));
        assertThat(envelope).isEqualTo(proof);
        assertThat(effects.findCaptureProof(command.intentId(), BigInteger.TWO, "CAPTURE", UUID.randomUUID())).isEmpty();
        capture.captureWithGate(command, grant(command));
        assertThat(jdbc.queryForMap("SELECT * FROM payment_closure_proof_history")).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_proof_versions", Integer.class)).isEqualTo(2);
        verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {175, 50})
    void enqueuesFinalCaptureOnceAndExactReplayKeepsDeliveryState(int openingBalance) {
        seedAccount(openingBalance);
        var command = command();
        var service = service(true, cohort(command));
        var committed = service.captureWithGate(command, grant(command));
        boolean funded = openingBalance >= 100;
        assertThat(committed.path("status").asText()).isEqualTo(funded ? "SUCCEEDED" : "FAILED");
        assertThat(committed.path("debitEvidence").asText()).isEqualTo(funded ? "POSTED" : "NO_DEBIT");
        assertThat(jdbc.queryForMap("""
                SELECT d.correlation_id, d.state, d.next_action, d.attempt_count, p.attempt_id, j.idempotency_key
                FROM payment_evidence_delivery d
                JOIN payment_journal_proof_history p USING (journal_id)
                JOIN operation_journal j USING (journal_id)
                """)).containsEntry("correlation_id", command.correlationId()).containsEntry("state", "PENDING")
                .containsEntry("next_action", "POST").containsEntry("attempt_count", 0L)
                .containsEntry("attempt_id", command.attemptId()).containsEntry("idempotency_key", command.idempotencyKey());
        jdbc.update("""
                UPDATE payment_evidence_delivery
                SET next_action = 'GET', attempt_count = 1, last_attempt_at = clock_timestamp(),
                    next_attempt_at = clock_timestamp() + interval '5 minutes'
                """);
        String beforeReplay = snapshot();

        assertThat(service.captureWithGate(command, grant(command))).isEqualTo(committed);
        assertThat(snapshot()).isEqualTo(beforeReplay);
        verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
    }

    @Test
    void conflictingCaptureCommandPreservesExistingDelivery() {
        seedAccount(175);
        var command = command();
        var service = service(true, cohort(command));
        assertThat(service.captureWithGate(command, grant(command)).path("status").asText())
                .isEqualTo("SUCCEEDED");
        assertThat(jdbc.update("""
                UPDATE payment_evidence_delivery
                SET next_action = 'GET', attempt_count = 1, last_attempt_at = clock_timestamp(),
                    next_attempt_at = clock_timestamp() + interval '5 minutes'
                WHERE state = 'PENDING' AND next_action = 'POST'
                """)).isOne();
        String beforeConflict = snapshot();
        var conflictingCommand = new CanonicalCaptureCommand(UUID.randomUUID(), command.correlationId(),
                command.intentId(), command.claimToken(), command.generation(), command.payloadHash(), command.orderId(),
                command.obligationId(), command.attemptId(), command.ownerPrincipalId(), command.amount(),
                command.currency(), command.idempotencyKey());

        assertThatThrownBy(() -> service.captureWithGate(conflictingCommand, grant(conflictingCommand)))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });
        assertThat(snapshot()).isEqualTo(beforeConflict);
        verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
        verifyNoMoreInteractions(gate);
    }

    @ParameterizedTest
    @ValueSource(ints = {175, 50})
    void deliveryInsertFailureRollsBackCaptureProofJournalAndEffect(int openingBalance) {
        seedAccount(openingBalance);
        var command = command();
        var service = service(true, cohort(command));
        String beforeCapture = snapshot();
        jdbc.execute("ALTER TABLE payment_evidence_delivery ADD CONSTRAINT reject_fixture_delivery CHECK (false)");

        assertThatThrownBy(() -> service.captureWithGate(command, grant(command)))
                .rootCause().isInstanceOfSatisfying(SQLException.class, error -> {
                    assertThat(error.getSQLState()).isEqualTo("23514");
                    assertThat(error.getMessage()).contains("reject_fixture_delivery");
                });
        assertThat(snapshot()).isEqualTo(beforeCapture);
        verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enablingMatchingCohortAfterCaptureDoesNotEnqueueOnReplay(boolean enabledOutsideCohort) {
        seedAccount(175);
        var command = command();
        String configuredCohort = enabledOutsideCohort ? command.orderId() + ":" + UUID.randomUUID() : cohort(command);
        var committed = service(enabledOutsideCohort, configuredCohort).captureWithGate(command, grant(command));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_journal_proof_history", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
        String beforeReplay = snapshot();

        assertThat(service(true, cohort(command)).captureWithGate(command, grant(command))).isEqualTo(committed);
        assertThat(snapshot()).isEqualTo(beforeReplay);
        verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
    }

    @Test
    void gateDenialDoesNotEnqueueForMatchingCohort() {
        seedAccount(175);
        var command = command();
        var service = service(true, cohort(command));
        String beforeCapture = snapshot();
        doThrow(new PaymentException(409, "GATE_DENIED", "Fixture denial"))
                .when(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));

        assertThatThrownBy(() -> service.captureWithGate(command, grant(command)))
                .isInstanceOfSatisfying(PaymentException.class, error -> assertThat(error.code()).isEqualTo("GATE_DENIED"));
        assertThat(snapshot()).isEqualTo(beforeCapture);
    }

    @Test
    void verifiedCaptureFixtureGrantDoesNotEnqueueForMatchingCohort() {
        seedAccount(175);
        var command = command();
        var service = service(true, cohort(command));
        var invocation = new PaymentEffectRepository.Invocation(command.commandId(), command.intentId(),
                "fixture-transaction", command.generation());
        var fixtureGrant = new CanonicalCaptureService.VerifiedCapture(command.ownerPrincipalId(),
                command.payloadHash(), 1, invocation);

        assertThat(service.capture(command, fixtureGrant).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_journal_proof_history", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
        verifyNoInteractions(gate);
    }

    @Test
    void onlyOneOfTwoWorkersClaimsTheDueDelivery() throws Exception {
        enqueueCapture();
        var firstWorker = deliveryClaims();
        var secondWorker = deliveryClaims();
        var ready = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(claimAtBarrier(firstWorker, ready));
            var second = workers.submit(claimAtBarrier(secondWorker, ready));
            var firstClaim = first.get(5, TimeUnit.SECONDS);
            var secondClaim = second.get(5, TimeUnit.SECONDS);

            assertThat(firstClaim.isPresent() ^ secondClaim.isPresent()).isTrue();
            var winner = firstClaim.or(() -> secondClaim).orElseThrow();
            assertThat(winner.attemptCount()).isOne();
            assertThat(winner.action()).isEqualTo(Action.POST);
            assertThat(jdbc.queryForMap("""
                    SELECT state, claim_token, attempt_count, next_attempt_at,
                           lease_until = last_attempt_at + interval '15 seconds' AS full_lease
                    FROM payment_evidence_delivery
                    """)).containsEntry("state", "IN_FLIGHT").containsEntry("claim_token", winner.token())
                    .containsEntry("attempt_count", 1L).containsEntry("next_attempt_at", null)
                    .containsEntry("full_lease", true);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void claimSkipsRowsLockedByAnotherWorker() {
        enqueueCapture();
        var claims = deliveryClaims();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT journal_id FROM payment_evidence_delivery FOR UPDATE", UUID.class);
            assertThat(claims.claimNext(Queue.DUE)).isEmpty();
        });
        assertThat(claims.claimNext(Queue.DUE)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "GET"})
    void reclaimPreservesActionAndRejectsExpiredOrReplacedToken(String savedAction) {
        var command = enqueueCapture();
        // Seed a previously persisted action independently of the sender transitions.
        jdbc.update("UPDATE payment_evidence_delivery SET next_action = ?", savedAction);
        var claims = deliveryClaims();
        var first = claims.claimNext(Queue.DUE).orElseThrow();
        Instant receivedAt = Instant.now();
        assertThat(claims.claimNext(Queue.EXPIRED)).isEmpty();
        jdbc.update("UPDATE payment_evidence_delivery SET lease_until = clock_timestamp() - interval '1 second'");
        String expired = snapshot();
        assertThat(complete(claims, first, receivedAt)).isFalse();
        assertThat(snapshot()).isEqualTo(expired);

        var reclaimed = claims.claimNext(Queue.EXPIRED).orElseThrow();
        assertThat(reclaimed.journalId()).isEqualTo(first.journalId());
        assertThat(reclaimed.correlationId()).isEqualTo(command.correlationId());
        assertThat(reclaimed.token()).isNotEqualTo(first.token());
        assertThat(reclaimed.action()).isEqualTo(Action.valueOf(savedAction));
        assertThat(reclaimed.attemptCount()).isEqualTo(2);
        String beforeCompletion = snapshot();
        assertThat(complete(claims, first, receivedAt)).isFalse();
        if (reclaimed.action() == Action.POST) {
            assertThat(claims.completeGet(reclaimed, receivedAt)).isFalse();
        } else {
            assertThat(claims.completePost(reclaimed, PostDisposition.ACCEPTED, receivedAt)).isFalse();
        }
        assertThat(snapshot()).isEqualTo(beforeCompletion);

        assertThat(complete(claims, reclaimed, receivedAt)).isTrue();
        assertThat(jdbc.queryForMap("""
                SELECT state, confirmation_source, receipt_disposition, attempt_count, next_action,
                       claim_token, lease_until, completed_at
                FROM payment_evidence_delivery
                """)).containsEntry("state", "DELIVERED").containsEntry("confirmation_source", savedAction)
                .containsEntry("receipt_disposition", reclaimed.action() == Action.POST ? "DUPLICATE" : null)
                .containsEntry("attempt_count", 2L).containsEntry("next_action", null)
                .containsEntry("claim_token", null).containsEntry("lease_until", null);
        String delivered = snapshot();
        assertThat(complete(claims, reclaimed, receivedAt)).isFalse();
        assertThat(snapshot()).isEqualTo(delivered);
    }

    @Test
    void reclaimedWorkerCanRetryAndHoldWhileExpiredTokenCannotChangeDelivery() {
        enqueueCapture();
        var claims = deliveryClaims();
        var first = claims.claimNext(Queue.DUE).orElseThrow();
        jdbc.update("UPDATE payment_evidence_delivery SET lease_until = clock_timestamp() - interval '1 second'");
        var reclaimed = claims.claimNext(Queue.EXPIRED).orElseThrow();
        String beforeRetry = snapshot();

        assertThat(claims.retry(first, Action.GET, Failure.POST_UNCERTAIN)).isFalse();
        assertThat(claims.hold(first, Failure.POST_CONFLICT)).isFalse();
        assertThat(snapshot()).isEqualTo(beforeRetry);
        assertThat(claims.retry(reclaimed, Action.GET, Failure.POST_UNCERTAIN)).isTrue();
        assertThat(jdbc.queryForMap("""
                SELECT state, next_action, attempt_count, last_failure_code, claim_token, lease_until
                FROM payment_evidence_delivery
                """)).containsEntry("state", "PENDING").containsEntry("next_action", "GET")
                .containsEntry("attempt_count", 2L).containsEntry("last_failure_code", "POST_UNCERTAIN")
                .containsEntry("claim_token", null).containsEntry("lease_until", null);

        jdbc.update("UPDATE payment_evidence_delivery SET next_attempt_at = clock_timestamp() - interval '1 second'");
        var get = claims.claimNext(Queue.DUE).orElseThrow();
        assertThat(get.action()).isEqualTo(Action.GET);
        assertThat(claims.hold(get, Failure.GET_INVALID_PROOF)).isTrue();
        assertThat(claims.claimNext(Queue.DUE)).isEmpty();
        assertThat(jdbc.queryForMap("""
                SELECT state, next_action, attempt_count, last_failure_code FROM payment_evidence_delivery
                """)).containsEntry("state", "HELD").containsEntry("next_action", "GET")
                .containsEntry("attempt_count", 3L).containsEntry("last_failure_code", "GET_INVALID_PROOF");
    }

    private CanonicalCaptureCommand enqueueCapture() {
        seedAccount(175);
        var command = command();
        service(true, cohort(command)).captureWithGate(command, grant(command));
        return command;
    }

    @ParameterizedTest
    @ValueSource(strings = {"evidence_hash = repeat('c', 64)", "result = '{}'::jsonb", "resource_version = 2",
            "command_id = gen_random_uuid()"})
    void deliveryProofReadRejectsTamperedHistory(String corruption) {
        var command = enqueueCapture();
        var claim = deliveryClaims().claimNext(Queue.DUE).orElseThrow();
        var effects = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        var original = effects.findDeliveryEnvelope(claim).orElseThrow();
        var ownerProof = effects.findCaptureProof(command.intentId(), BigInteger.ONE, "CAPTURE", command.commandId())
                .orElseThrow().deepCopy();
        ((ObjectNode) ownerProof).remove(List.of("commandKey", "result", "closure", "tombstone"));
        assertThat(original).isEqualTo(ownerProof);

        // Model corrupt persisted data in the isolated test schema.
        jdbc.execute("ALTER TABLE payment_journal_proof_history DISABLE TRIGGER payment_journal_proof_history_append_only");
        jdbc.update("UPDATE payment_journal_proof_history SET " + corruption);

        assertThat(effects.findDeliveryEnvelope(claim)).isEmpty();
    }

    @Test
    void deliveryProofReadRejectsJournalKeyMismatch() {
        enqueueCapture();
        var claim = deliveryClaims().claimNext(Queue.DUE).orElseThrow();
        var effects = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        assertThat(effects.findDeliveryEnvelope(claim)).isPresent();
        jdbc.execute("ALTER TABLE operation_journal DISABLE TRIGGER payment_operation_journal_append_only");
        jdbc.update("UPDATE operation_journal SET idempotency_key = 'wrong-capture-key'");
        assertThat(effects.findDeliveryEnvelope(claim)).isEmpty();
    }

    private PaymentEvidenceDeliveryClaims deliveryClaims() {
        return transactional(new PaymentEvidenceDeliveryClaims(jdbc), PaymentEvidenceDeliveryClaims.class);
    }

    private static Callable<Optional<PaymentEvidenceDeliveryClaims.Claim>> claimAtBarrier(
            PaymentEvidenceDeliveryClaims worker, CyclicBarrier ready) {
        return () -> {
            ready.await(5, TimeUnit.SECONDS);
            return worker.claimNext(Queue.DUE);
        };
    }

    private static boolean complete(PaymentEvidenceDeliveryClaims claims,
            PaymentEvidenceDeliveryClaims.Claim claim, Instant receivedAt) {
        return claim.action() == Action.POST
                ? claims.completePost(claim, PostDisposition.DUPLICATE, receivedAt)
                : claims.completeGet(claim, receivedAt);
    }

    private CanonicalCaptureService service(boolean enabled, String cohort) {
        var effects = transactional(new PaymentEffectRepository(jdbc, mode, enabled, cohort), PaymentEffectRepository.class);
        var replay = new CanonicalCaptureReplayRepository(jdbc, new ObjectMapper());
        return transactional(new CanonicalCaptureService(effects, replay, gate), CanonicalCaptureService.class);
    }

    private <T> T transactional(T target, Class<T> type) {
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        return type.cast(proxy.getProxy());
    }

    private void seedAccount(int balance) {
        jdbc.update("INSERT INTO mock_accounts(account_id, principal_id, currency, balance) VALUES ('ACCT-1', 'OWNER-1', 'VND', ?)",
                balance);
    }

    private static CanonicalCaptureCommand command() {
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        return new CanonicalCaptureCommand(UUID.randomUUID(), "Original-Correlation-1", UUID.randomUUID(),
                UUID.randomUUID(), 1, "a".repeat(64), "ORD-1", obligation, attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
    }

    private static String cohort(CanonicalCaptureCommand command) {
        return command.orderId() + ":" + command.attemptId();
    }

    private static CanonicalCaptureService.VerifiedAttempt grant(CanonicalCaptureCommand command) {
        return new CanonicalCaptureService.VerifiedAttempt(command.ownerPrincipalId(), command.payloadHash(), 1);
    }

    private String snapshot() {
        return jdbc.queryForObject("""
                SELECT jsonb_build_array(
                    (SELECT jsonb_agg(to_jsonb(a) ORDER BY account_id) FROM mock_accounts a),
                    (SELECT jsonb_agg(to_jsonb(o) ORDER BY obligation_id) FROM payment_obligations o),
                    (SELECT jsonb_agg(to_jsonb(a) ORDER BY attempt_id) FROM payment_attempts a),
                    (SELECT jsonb_agg(to_jsonb(l) ORDER BY operation_key) FROM payment_ledger l),
                    (SELECT jsonb_agg(to_jsonb(j) ORDER BY journal_id) FROM operation_journal j),
                    (SELECT jsonb_agg(to_jsonb(p) ORDER BY journal_id) FROM payment_journal_proof_history p),
                    (SELECT jsonb_agg(to_jsonb(d) ORDER BY journal_id) FROM payment_evidence_delivery d)
                )::text
                """, String.class);
    }
}
