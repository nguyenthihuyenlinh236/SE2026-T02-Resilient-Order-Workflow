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
import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import com.example.orderworkflow.payment.service.CanonicalRefundCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundHttpFacade;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.RefundTransaction;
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
    void ownerReplayOfAttemptOnePreservesSuccessfulAttemptTwo() {
        seedAccount(50);
        var first = command();
        var capture = service(true, cohort(first));
        capture.captureWithGate(first, grant(first));
        acceptClosure(first);
        var binding = closureBinding(first);
        var owner = closureOwner();
        var historical = owner.close(binding, first.claimToken(), first.generation(), first.correlationId());
        jdbc.update("UPDATE mock_accounts SET balance=200");
        UUID attempt = UUID.randomUUID();
        var second = new CanonicalCaptureCommand(UUID.randomUUID(), first.correlationId(), UUID.randomUUID(),
                UUID.randomUUID(), 2, "b".repeat(64), first.orderId(), first.obligationId(), attempt,
                first.ownerPrincipalId(), first.amount(), first.currency(),
                "payment:capture:" + first.obligationId() + ":" + attempt + ":v1");
        service(true, cohort(second)).captureWithGate(second,
                new CanonicalCaptureService.VerifiedAttempt(second.ownerPrincipalId(), second.payloadHash(), 2));
        String before = snapshot();
        org.mockito.Mockito.clearInvocations(gate);
        assertThat(owner.close(binding, UUID.randomUUID(), 3, first.correlationId())).isEqualTo(historical);
        assertThat(owner.read(binding.closureId())).isEqualTo(historical);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class))
                .isEqualTo(second.attemptId());
        assertThat(jdbc.queryForObject("SELECT attempt_id FROM payment_ledger", UUID.class)).isEqualTo(second.attemptId());
        verifyNoInteractions(gate);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void captureAndClosureSerializeThroughObligationGuard(boolean closureFirst) throws Exception {
        seedAccount(175);
        var command = command();
        var binding = closureBinding(command);
        var owner = closureOwner();
        var capture = service(true, cohort(command));
        acceptClosure(command);
        // Create only the identity guard so both contenders lock the same durable row.
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                new PaymentEffectRepository(jdbc, mode).lockClosureScope(command.orderId(), command.obligationId(),
                        command.ownerPrincipalId(), command.attemptId()));
        var workers = Executors.newSingleThreadExecutor();
        var started = new java.util.concurrent.CountDownLatch(1);
        try {
            var future = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.queryForObject("SELECT obligation_id FROM payment_obligations FOR UPDATE", UUID.class);
                int holderPid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                if (closureFirst) owner.close(binding, command.claimToken(), command.generation(), command.correlationId());
                else capture.captureWithGate(command, grant(command));
                var waiting = workers.submit(() -> {
                    started.countDown();
                    if (closureFirst) return capture.captureWithGate(command, grant(command));
                    return owner.close(binding, command.claimToken(), command.generation(), command.correlationId());
                });
                try {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() ->
                            jdbc.queryForObject("""
                                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity
                                      WHERE pid <> ? AND ?=ANY(pg_blocking_pids(pid)))
                                    """, Boolean.class, holderPid, holderPid));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return waiting;
            });
            if (closureFirst) {
                assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IllegalStateException.class)
                        .hasRootCauseMessage("Capture Attempt is closed for this generation");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM closure_tombstones", Integer.class)).isOne();
            } else {
                assertThat(future.get(10, TimeUnit.SECONDS).path("status").asText()).isEqualTo("EFFECT_FOUND");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isOne();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM closure_tombstones", Integer.class)).isZero();
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void staleGenerationDeniedByGateRollsBackOwnerGuardAndBinding() {
        var command = command();
        org.mockito.Mockito.when(gate.requireCaptureClosureAccepted(any(), any(), any(), any(), any(), any(),
                any(), org.mockito.ArgumentMatchers.anyLong(), any()))
                .thenThrow(new PaymentException(409, "GATE_DENIED", "STALE_GENERATION"));
        assertThatThrownBy(() -> closureOwner().close(closureBinding(command), command.claimToken(),
                command.generation(), command.correlationId()))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
        for (String table : List.of("payment_obligations", "payment_closure_bindings", "closure_journal",
                "closure_tombstones", "payment_closure_proof_history", "payment_closure_decisions")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }

    @Test
    void closureProofSurvivesRealPostgresRestart() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(postgres != null, "External database must not be restarted");
        var command = command();
        acceptClosure(command);
        var binding = closureBinding(command);
        var original = closureOwner().close(binding, command.claimToken(), command.generation(), command.correlationId());
        postgres.getDockerClient().restartContainerCmd(postgres.getContainerId()).exec();
        var ports = postgres.getDockerClient().inspectContainerCmd(postgres.getContainerId()).exec()
                .getNetworkSettings().getPorts().getBindings();
        String port = ports.get(com.github.dockerjava.api.model.ExposedPort.tcp(5432))[0].getHostPortSpec();
        url = "jdbc:postgresql://" + postgres.getHost() + ":" + port + "/" + postgres.getDatabaseName();
        var dataSource = (DriverManagerDataSource) jdbc.getDataSource();
        dataSource.setUrl(url + "?currentSchema=" + schema);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(30)).ignoreExceptions()
                .untilAsserted(() -> assertThat(closureOwner().read(binding.closureId())).isEqualTo(original));
        org.mockito.Mockito.clearInvocations(gate);
        assertThat(closureOwner().close(binding, UUID.randomUUID(), command.generation()+1,
                command.correlationId())).isEqualTo(original);
        verifyNoInteractions(gate);
    }

    @Test
    void expiredOwnerTransactionAfterLockWaitCannotCallGateOrPersistBinding() throws Exception {
        var command = command();
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                new PaymentEffectRepository(jdbc, mode).lockClosureScope(command.orderId(), command.obligationId(),
                        command.ownerPrincipalId(), command.attemptId()));
        var workers = Executors.newSingleThreadExecutor();
        var pending = new java.util.concurrent.CompletableFuture<Integer>();
        try {
            var result = new TransactionTemplate(transactions).execute(tx -> {
                jdbc.queryForObject("SELECT obligation_id FROM payment_obligations FOR UPDATE", UUID.class);
                int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                var future = workers.submit(() -> {
                    var bounded = new TransactionTemplate(transactions);
                    bounded.setTimeout(1);
                    return bounded.execute(inner -> {
                        pending.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        return closureOwner().close(closureBinding(command), command.claimToken(),
                                command.generation(), command.correlationId());
                    });
                });
                int blocked = pending.orTimeout(5, TimeUnit.SECONDS).join();
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() ->
                        jdbc.queryForObject("SELECT ?=ANY(pg_blocking_pids(?))", Boolean.class, holder, blocked));
                // Wait for the bounded query to fail while the winning lock remains held.
                assertThatThrownBy(() -> future.get(4, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class);
                return future;
            });
            assertThat(result.isDone()).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_bindings", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM closure_journal", Integer.class)).isZero();
            verifyNoInteractions(gate);
        } finally {
            workers.shutdownNow();
        }
    }

    private void acceptClosure(CanonicalCaptureCommand command) {
        org.mockito.Mockito.when(gate.requireCaptureClosureAccepted(any(), any(), any(), any(), any(), any(),
                any(), org.mockito.ArgumentMatchers.anyLong(), any())).thenAnswer(invocation ->
                new PaymentOrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), Instant.now(), invocation.getArgument(7)));
    }

    @Test
    void committedCaptureClosureFindsExactEffectWithoutAnotherDebit() {
        var command = enqueueCapture();
        var before = jdbc.queryForList("SELECT to_jsonb(l)::text FROM payment_ledger l");
        var balance = jdbc.queryForMap("SELECT balance,version FROM mock_accounts");
        var pointer = jdbc.queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class);
        acceptClosure(command);
        var proof = closureOwner().close(closureBinding(command), command.claimToken(),
                command.generation(), command.correlationId());
        assertThat(proof.path("status").asText()).isEqualTo("EFFECT_FOUND");
        assertThat(proof.path("resourceVersion").intValue()).isEqualTo(2);
        assertThat(proof.at("/closure/effectId").asText()).isEqualTo(
                jdbc.queryForObject("SELECT payment_id FROM payment_attempts", String.class));
        assertThat(jdbc.queryForList("SELECT to_jsonb(l)::text FROM payment_ledger l")).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT balance,version FROM mock_accounts")).isEqualTo(balance);
        assertThat(jdbc.queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class)).isEqualTo(pointer);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM closure_tombstones", Integer.class)).isZero();
        var reader = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        assertThat(reader.findExactProof(command.intentId(), BigInteger.TWO, "CAPTURE", command.commandId())).contains(proof);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "IN_PROGRESS"})
    void ownerClosurePreservesDurableUnresolvedAttempt(String state) {
        seedAccount(175);
        var command = command();
        var effects = new PaymentEffectRepository(jdbc, mode);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            effects.prepareCapture(command, command.ownerPrincipalId(), command.payloadHash(), 1,
                    new PaymentEffectRepository.Invocation(command.commandId(), command.intentId(),
                            UUID.randomUUID().toString(), command.generation()));
            jdbc.update("UPDATE payment_attempts SET status=? WHERE attempt_id=?", state, command.attemptId());
        });
        var before = jdbc.queryForMap("SELECT * FROM payment_attempts");
        acceptClosure(command);
        var proof = closureOwner().close(closureBinding(command), command.claimToken(),
                command.generation(), command.correlationId());
        assertThat(proof.path("status").asText()).isEqualTo("EFFECT_UNRESOLVED");
        assertThat(proof.at("/closure/closedAt").isNull()).isTrue();
        assertThat(proof.path("tombstone").isNull()).isTrue();
        assertThat(jdbc.queryForMap("SELECT * FROM payment_attempts")).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM closure_tombstones", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyClosureRejectsConflictOrUnverifiableBindingWithoutWrites(boolean conflictingHash) {
        var command = command();
        var binding = closureBinding(command);
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(state -> {
            new PaymentEffectRepository(jdbc, mode).lockClosureScope(command.orderId(), command.obligationId(),
                    command.ownerPrincipalId(), command.attemptId());
            jdbc.update("""
                    INSERT INTO closure_journal(closure_id,idempotency_key,obligation_id,operation,
                        attempt_id,command_id,request_hash,status)
                    VALUES (?,?,?,'CAPTURE',?,?,?,'EFFECT_UNRESOLVED')
                    """, binding.closureId(), binding.closureKey(), binding.obligationId(), binding.attemptId(),
                    binding.originalCommand(), conflictingHash ? "d".repeat(64) : binding.closureHash());
        });
        var before = jdbc.queryForMap("SELECT * FROM closure_journal");
        assertThatThrownBy(() -> closureOwner().close(binding, command.claimToken(), command.generation(),
                command.correlationId())).isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.status()).isEqualTo(conflictingHash ? 409 : 503));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_bindings", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_decisions", Integer.class)).isZero();
        assertThat(jdbc.queryForMap("SELECT * FROM closure_journal")).isEqualTo(before);
        verifyNoInteractions(gate);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_EFFECT", "FOUND", "NO_EFFECT_WITH_PRIOR", "FOUND_WITH_PRIOR"})
    void finalReplayWithoutDecisionFailsBeforeGate(String scenario) {
        var command = scenario.startsWith("FOUND") ? enqueueCapture() : command();
        var binding = closureBinding(command);
        if (scenario.endsWith("WITH_PRIOR")) {
            // Persist a prior unresolved observation with its own valid decision.
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                new PaymentEffectRepository(jdbc, mode).lockClosureScope(command.orderId(), command.obligationId(),
                        command.ownerPrincipalId(), command.attemptId());
                var bindings = new com.example.orderworkflow.payment.repository.PaymentClosureBindings(jdbc);
                bindings.bindNew(binding);
                new com.example.orderworkflow.payment.repository.PaymentClosureStore(jdbc, bindings).append(binding,
                        new PaymentOrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID(),
                                UUID.randomUUID(), Instant.now(), command.generation()), "EFFECT_UNRESOLVED", null);
            });
        }
        acceptClosure(command);
        var owner = closureOwner();
        owner.close(binding, command.claimToken(), command.generation(), command.correlationId());
        org.mockito.Mockito.clearInvocations(gate);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.execute("ALTER TABLE payment_closure_decisions DISABLE TRIGGER payment_closure_decisions_append_only");
            jdbc.update("DELETE FROM payment_closure_decisions WHERE resource_version=(SELECT max(resource_version) FROM payment_closure_decisions)");
            var before = jdbc.queryForList("SELECT to_jsonb(p)::text FROM payment_closure_proof_history p ORDER BY resource_version");
            var journal = jdbc.queryForList("SELECT to_jsonb(j)::text FROM closure_journal j");
            assertThatThrownBy(() -> owner.close(binding, command.claimToken(), command.generation(), command.correlationId()))
                    .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(503));
            verifyNoInteractions(gate);
            assertThat(jdbc.queryForList("SELECT to_jsonb(p)::text FROM payment_closure_proof_history p ORDER BY resource_version")).isEqualTo(before);
            assertThat(jdbc.queryForList("SELECT to_jsonb(j)::text FROM closure_journal j")).isEqualTo(journal);
            tx.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_EFFECT", "FOUND", "NO_EFFECT_WITH_PRIOR", "FOUND_WITH_PRIOR"})
    void currentClosureGetRejectsMissingOrMismatchedFinalHistory(String scenario) {
        var command = scenario.startsWith("FOUND") ? enqueueCapture() : command();
        var binding = closureBinding(command);
        if (scenario.endsWith("WITH_PRIOR")) {
            // Persist a prior unresolved observation with its own valid decision.
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                new PaymentEffectRepository(jdbc, mode).lockClosureScope(command.orderId(), command.obligationId(),
                        command.ownerPrincipalId(), command.attemptId());
                var bindings = new com.example.orderworkflow.payment.repository.PaymentClosureBindings(jdbc);
                bindings.bindNew(binding);
                new com.example.orderworkflow.payment.repository.PaymentClosureStore(jdbc, bindings).append(binding,
                        new PaymentOrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID(),
                                UUID.randomUUID(), Instant.now(), command.generation()), "EFFECT_UNRESOLVED", null);
            });
        }
        acceptClosure(command);
        var owner = closureOwner();
        var finalProof = owner.close(binding, command.claimToken(), command.generation(), command.correlationId());
        assertThat(owner.read(binding.closureId())).isEqualTo(finalProof);
        var effects = transactional(new PaymentEffectRepository(jdbc, mode), PaymentEffectRepository.class);
        var history = jdbc.queryForList("SELECT resource_version FROM payment_closure_proof_history ORDER BY resource_version", java.math.BigDecimal.class);
        var oldest = history.get(0).toBigIntegerExact();
        var historical = effects.findExactProof(command.intentId(), oldest, "CAPTURE", command.commandId()).orElseThrow();
        for (String fault : List.of("proof", "decision", "snapshot", "decisionMismatch")) {
            org.mockito.Mockito.clearInvocations(gate);
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.execute("ALTER TABLE payment_closure_decisions DISABLE TRIGGER payment_closure_decisions_append_only");
                jdbc.execute("ALTER TABLE payment_closure_proof_history DISABLE TRIGGER payment_closure_proof_history_append_only");
                var version = finalProof.path("resourceVersion").bigIntegerValue();
                if (fault.equals("proof") || fault.equals("decision")) {
                    jdbc.update("DELETE FROM payment_closure_decisions WHERE resource_version=?",new java.math.BigDecimal(version));
                    if (fault.equals("proof")) jdbc.update("DELETE FROM payment_closure_proof_history WHERE resource_version=?",new java.math.BigDecimal(version));
                } else if (fault.equals("snapshot")) {
                    jdbc.update("UPDATE payment_closure_proof_history SET snapshot=jsonb_set(snapshot,'{closure,closureRequestHash}',to_jsonb(repeat('d',64))) WHERE resource_version=?",new java.math.BigDecimal(version));
                } else {
                    jdbc.update("UPDATE payment_closure_decisions SET generation=generation+1 WHERE resource_version=?",new java.math.BigDecimal(version));
                }
                var before = paymentClosureHistory();
                assertThatThrownBy(() -> owner.read(binding.closureId()))
                    .as(scenario + ":" + fault)
                    .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(503));
                verifyNoInteractions(gate);
                assertThat(paymentClosureHistory()).isEqualTo(before);
                if (scenario.endsWith("WITH_PRIOR")) {
                    assertThat(historical.path("status").asText()).isEqualTo("EFFECT_UNRESOLVED");
                    assertThat(effects.findExactProof(command.intentId(),oldest,"CAPTURE",command.commandId())).contains(historical);
                }
                tx.setRollbackOnly();
            });
        }
        assertThat(owner.read(binding.closureId())).isEqualTo(finalProof);
    }

    private java.util.Map<String,Object> paymentClosureHistory() {
        var snapshot = new java.util.LinkedHashMap<String,Object>();
        for (String table : List.of("payment_closure_bindings","closure_journal","closure_tombstones",
                "payment_closure_proof_history","payment_closure_decisions","payment_proof_versions")) {
            snapshot.put(table,jdbc.queryForList("SELECT to_jsonb(x)::text FROM " + table + " x ORDER BY 1"));
        }
        return snapshot;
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
        assertThat(owner.read(binding.closureId())).isEqualTo(first);
        verifyNoMoreInteractions(gate);
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(state -> {
            jdbc.execute("ALTER TABLE payment_closure_decisions DISABLE TRIGGER payment_closure_decisions_append_only");
            jdbc.update("DELETE FROM payment_closure_decisions");
            assertThatThrownBy(() -> effects.findExactProof(command.intentId(), BigInteger.ONE, "CAPTURE", command.commandId()))
                    .isInstanceOf(IllegalStateException.class);
            state.setRollbackOnly();
        });
        tx.executeWithoutResult(state -> {
            jdbc.execute("ALTER TABLE payment_closure_proof_history DISABLE TRIGGER payment_closure_proof_history_append_only");
            jdbc.update("""
                    UPDATE payment_closure_proof_history
                    SET snapshot=jsonb_set(snapshot,'{closure,closureRequestHash}',to_jsonb(repeat('d',64)))
                    """);
            assertThatThrownBy(() -> effects.findExactProof(command.intentId(), BigInteger.ONE, "CAPTURE", command.commandId()))
                    .isInstanceOf(IllegalStateException.class);
            state.setRollbackOnly();
        });
        assertThat(effects.findExactProof(command.intentId(), BigInteger.ONE, "CAPTURE", command.commandId())).contains(first);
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void finalClosureQueuesExactOriginalWireIdentityOnce(boolean captured) {
        var command = captured ? enqueueCapture() : command();
        acceptClosure(command);
        var owner = closureOwner(cohort(command));
        var binding = closureBinding(command);
        var proof = owner.close(binding, command.claimToken(), command.generation(), command.correlationId());
        assertThat(owner.close(binding, UUID.randomUUID(), command.generation()+1, command.correlationId())).isEqualTo(proof);
        var claims = deliveryClaims();
        if (captured) assertThat(claims.claimNext(Queue.DUE)).isPresent();
        var claim = claims.claimNext(Queue.DUE).orElseThrow();
        var effects = transactional(new PaymentEffectRepository(jdbc, mode, true, cohort(command)), PaymentEffectRepository.class);
        var envelope = effects.findDeliveryEnvelope(claim).orElseThrow();
        assertThat(envelope.size()).isEqualTo(16);
        envelope.fields().forEachRemaining(field -> assertThat(field.getValue()).isEqualTo(proof.get(field.getKey())));
        assertThat(envelope.path("status").asText()).isEqualTo(captured ? "EFFECT_FOUND" : "NO_EFFECT");
        assertThat(envelope.path("intentId").asText()).isEqualTo(command.intentId().toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isEqualTo(captured ? 1 : 0);
        assertThat(claims.claimNext(Queue.DUE)).isEmpty();
    }
    @Test
    void closureDeliveryFailureRollsBackDecisionVersionAndGuard() {
        var command = command();
        acceptClosure(command);
        jdbc.execute("""
                CREATE FUNCTION reject_closure_delivery() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture rollback'; END $$;
                CREATE TRIGGER reject_delivery BEFORE INSERT ON payment_evidence_delivery
                FOR EACH ROW EXECUTE FUNCTION reject_closure_delivery()
                """);
        var owner = closureOwner(cohort(command));
        assertThatThrownBy(() -> owner.close(closureBinding(command), command.claimToken(), command.generation(),
                command.correlationId())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        for (String table : List.of("closure_journal", "closure_tombstones", "payment_closure_decisions",
                "payment_closure_bindings", "payment_closure_proof_history", "payment_proof_versions",
                "payment_evidence_delivery", "payment_ledger", "payment_obligations")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }
    private com.example.orderworkflow.payment.service.PaymentCaptureClosureService closureOwner() {
        return closureOwner("");
    }

    private com.example.orderworkflow.payment.service.PaymentCaptureClosureService closureOwner(String cohort) {
        var bindings = new com.example.orderworkflow.payment.repository.PaymentClosureBindings(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode, true, cohort);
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
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            UUID duplicateJournal = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO operation_journal
                    SELECT ?,owner_service,operation,command_id,intent_id,'OLD-WRITER',idempotency_key || ':fixture',
                           request_hash,hash_schema_version,response_snapshot,final_status,completed_at
                    FROM operation_journal WHERE intent_id=?
                    """, duplicateJournal, command.intentId());
            jdbc.update("""
                    INSERT INTO payment_journal_proof_history
                    SELECT ?,intent_id,command_id,operation,attempt_id,1,'OLD-WRITER-PROOF',observed_at,evidence_hash,result
                    FROM payment_journal_proof_history WHERE intent_id=?
                    """, duplicateJournal, command.intentId());
        })).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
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
    @org.junit.jupiter.params.provider.CsvSource({
            "POST,false", "GET,false", "POST,true", "GET,true"})
    void reclaimPreservesActionAndRejectsExpiredOrReplacedToken(String savedAction, boolean closure) {
        var command = closure ? enqueueClosureForRecovery() : enqueueCapture();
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
        assertThat(reclaimed.deliveryId()).isEqualTo(first.deliveryId());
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reclaimedWorkerCanRetryAndHoldWhileExpiredTokenCannotChangeDelivery(boolean closure) {
        if (closure) {
            enqueueClosureForRecovery();
        } else {
            enqueueCapture();
        }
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

    @Test
    void closureHistoricalProofSurvivesDeliveryTakeover() {
        var command = enqueueClosureForRecovery();
        var claims = deliveryClaims();
        var effects = transactional(
                new PaymentEffectRepository(jdbc, mode, true, cohort(command)),
                PaymentEffectRepository.class);

        String historySql = """
                SELECT to_jsonb(p)::text
                FROM payment_closure_proof_history p
                WHERE intent_id = ? AND resource_version = 1
                """;

        String before = jdbc.queryForObject(
                historySql, String.class, command.intentId());

        var first = claims.claimNext(Queue.DUE).orElseThrow();
        var envelope = effects.findDeliveryEnvelope(first).orElseThrow();

        assertThat(envelope.size()).isEqualTo(16);
        assertThat(envelope.path("status").asText()).isEqualTo("NO_EFFECT");

        jdbc.update("""
                UPDATE payment_evidence_delivery
                SET lease_until = clock_timestamp() - interval '1 second'
                WHERE delivery_id = ?
                """, first.deliveryId());

        var reclaimed = claims.claimNext(Queue.EXPIRED).orElseThrow();

        assertThat(reclaimed.deliveryId()).isEqualTo(first.deliveryId());
        assertThat(reclaimed.token()).isNotEqualTo(first.token());
        assertThat(effects.findDeliveryEnvelope(reclaimed)).contains(envelope);

        assertThat(complete(claims, first, Instant.now())).isFalse();
        assertThat(complete(claims, reclaimed, Instant.now())).isTrue();

        assertThat(jdbc.queryForObject(
                historySql, String.class, command.intentId())).isEqualTo(before);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_proof_versions",
                Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_evidence_delivery",
                Integer.class)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_ledger",
                Integer.class)).isZero();

        assertThat(claims.claimNext(Queue.DUE)).isEmpty();
    }

    private CanonicalCaptureCommand enqueueClosureForRecovery() {
        var command = command();
        acceptClosure(command);
        var proof = closureOwner(cohort(command)).close(
                closureBinding(command), command.claimToken(),
                command.generation(), command.correlationId());

        assertThat(proof.path("status").asText()).isEqualTo("NO_EFFECT");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_evidence_delivery
                WHERE journal_id IS NULL
                  AND closure_original_intent_id = ?
                  AND closure_resource_version = 1
                """, Integer.class, command.intentId())).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        return command;
    }

    private CanonicalRefundHttpFacade refundFacade(CanonicalCaptureCommand capture, String profile) {
        var pair = cohort(capture);
        var effects = transactional(new PaymentEffectRepository(jdbc, mode, true, pair), PaymentEffectRepository.class);
        var bindings = new RefundCaptureBindingRepository(jdbc);
        var replay = new RefundReplayRepository(jdbc, new ObjectMapper());
        var writer = transactional(new RefundTransaction(effects, bindings, replay, gate), RefundTransaction.class);
        var environment = new org.springframework.mock.env.MockEnvironment();
        environment.setActiveProfiles(profile);
        return new CanonicalRefundHttpFacade(bindings, replay, writer, environment, pair, pair);
    }

    private CanonicalRefundCommand refundCommand(CanonicalCaptureCommand capture) {
        String payment = jdbc.queryForObject("SELECT payment_id FROM payment_attempts WHERE attempt_id=?",
                String.class, capture.attemptId());
        var identity = new CanonicalRefundIdentity(capture.orderId(), payment,
                CanonicalRefundIdentity.Reason.ORDER_EXPIRED, UUID.randomUUID(), UUID.randomUUID());
        return new CanonicalRefundCommand(identity, "trace", UUID.randomUUID(), 2);
    }

    private void allowRefund(CanonicalCaptureCommand capture) {
        org.mockito.Mockito.when(gate.requireRefundAccepted(any(), eq(capture.attemptId()))).thenAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive()).isTrue();
            // A second connection cannot acquire any of the financial locks during Gate.
            try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
                for (String table : List.of("mock_accounts", "payment_obligations", "payment_attempts")) {
                    try (var rows = statement.executeQuery("SELECT * FROM " + table + " FOR UPDATE SKIP LOCKED")) {
                        assertThat(rows.next()).as(table).isFalse();
                    }
                }
                try (var rows = statement.executeQuery("SELECT * FROM refund_obligations")) {
                    assertThat(rows.next()).isFalse();
                }
            }
            return new PaymentOrderGateClient.AcceptedDecision(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), Instant.now(), 2);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentRefundUnderOwnerLocks(boolean conflict) throws Exception {
        var capture = enqueueCapture();
        var command = refundCommand(capture);
        var other = conflict ? refundCommand(capture) : command;
        var facade = refundFacade(capture, "integration");
        var disabled = refundFacade(capture, "production");
        assertThatThrownBy(() -> disabled.refund(command)).isInstanceOfSatisfying(PaymentException.class,
                error -> assertThat(error.status()).isEqualTo(503));
        var history = jdbc.queryForMap("SELECT * FROM payment_journal_proof_history");
        allowRefund(capture);
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = List.of(command, other).stream().map(request -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    return facade.refund(request);
                } catch (PaymentException ex) {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                    return null;
                }
            })).toList();
            var first = results.get(0).get(15, TimeUnit.SECONDS);
            var second = results.get(1).get(15, TimeUnit.SECONDS);
            if (conflict) assertThat((first == null) != (second == null)).isTrue();
            else assertThat(first).isNotNull().isEqualTo(second);
            var winner = first == null ? other : command;
            var saved = disabled.refund(winner);
            assertThat(saved).isEqualTo(first == null ? second : first);
            assertThat(saved.size()).isEqualTo(10);
            assertThat(saved.path("status").asText()).isEqualTo("SUCCEEDED");
        } finally {
            pool.shutdownNow();
        }
        verify(gate).requireRefundAccepted(any(), eq(capture.attemptId()));
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", java.math.BigDecimal.class))
                .isEqualByComparingTo("175");
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(jdbc.queryForMap("SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'"))
                .isEqualTo(history);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT resource_version FROM payment_journal_proof_history WHERE operation='REFUND'",
                Integer.class)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DENIED", "TIMEOUT", "payment_ledger", "operation_journal",
            "payment_journal_proof_history", "payment_evidence_delivery"})
    void refundFailureRollsBackAllWrites(String point) {
        var capture = enqueueCapture();
        var command = refundCommand(capture);
        var facade = refundFacade(capture, "integration");
        String before = snapshot();
        if (point.equals("DENIED") || point.equals("TIMEOUT")) {
            int status = point.equals("DENIED") ? 409 : 503;
            doThrow(new PaymentException(status, point, "fixture")).when(gate).requireRefundAccepted(any(), any());
            assertThatThrownBy(() -> facade.refund(command)).isInstanceOfSatisfying(PaymentException.class,
                    error -> assertThat(error.status()).isEqualTo(status));
        } else {
            allowRefund(capture);
            jdbc.execute("CREATE FUNCTION reject_write() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN RAISE EXCEPTION 'rollback'; END $$");
            jdbc.execute("CREATE TRIGGER deny BEFORE INSERT ON " + point + " FOR EACH ROW EXECUTE FUNCTION reject_write()");
            assertThatThrownBy(() -> facade.refund(command)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        verify(gate).requireRefundAccepted(command, capture.attemptId());
        assertThat(snapshot()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refund_obligations", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_proof_versions", Integer.class)).isOne();
    }

    @Test
    void isolatedFailedRefundRetainsDebitAndReplaysManualOutcome() {
        var capture = enqueueCapture();
        var command = refundCommand(capture);
        var effects = transactional(new PaymentEffectRepository(jdbc, mode, true, cohort(capture)), PaymentEffectRepository.class);
        var bindings = new RefundCaptureBindingRepository(jdbc);
        var replay = new RefundReplayRepository(jdbc, new ObjectMapper());
        var writer = transactional(new com.example.orderworkflow.payment.service.FailedRefundTransaction(
                effects, bindings, replay, gate), RefundTransaction.class);
        allowRefund(capture);
        var result = writer.execute(command, bindings.requireBinding(command.identity()));
        assertThat(result.path("status").asText()).isEqualTo("FAILED");
        assertThat(result.path("refundedAt").isNull()).isTrue();
        assertThat(refundFacade(capture, "production").refund(command)).isEqualTo(result);
        verify(gate).requireRefundAccepted(command, capture.attemptId());
        assertThat(jdbc.queryForObject("SELECT manual_intervention FROM refund_obligations", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(75);
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        var claims = deliveryClaims();
        assertThat(claims.claimNext(Queue.DUE)).isPresent();
        var envelope = effects.findDeliveryEnvelope(claims.claimNext(Queue.DUE).orElseThrow()).orElseThrow();
        assertThat(envelope.path("status").asText()).isEqualTo("FAILED");
        assertThat(envelope.path("reasonCode").asText()).isEqualTo("VERIFIED_FAILURE");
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
        var attributes = new AnnotationTransactionAttributeSource();
        var environment = new org.springframework.core.env.StandardEnvironment();
        attributes.setEmbeddedValueResolver(environment::resolveRequiredPlaceholders);
        proxy.addAdvice(new TransactionInterceptor(transactions, attributes));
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
