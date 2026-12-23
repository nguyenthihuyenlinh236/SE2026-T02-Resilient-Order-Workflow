package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

class PaymentDemoAdmissionIntegrationTests {

    @Test
    void admissionRejectsWrongIdentityRollsBackAndBoundsReplay() {
        try (var database = new PostgreSQLContainer<>("postgres:16-alpine")) {
            database.start();

            var ds = new DriverManagerDataSource(
                    database.getJdbcUrl(),
                    database.getUsername(),
                    database.getPassword());

            Flyway.configure().dataSource(ds).load().migrate();

            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
            var mode = new PaymentWriteModeRepository(jdbc);
            var effects = new PaymentEffectRepository(jdbc, mode);
            var replay = new CanonicalCaptureReplayRepository(
                    jdbc, new ObjectMapper());
            var gate = mock(PaymentOrderGateClient.class);
            var service = new CanonicalCaptureService(effects, replay, gate);

            tx.executeWithoutResult(s -> mode.cutOverToCanonical());

            jdbc.update("""
                    INSERT INTO mock_accounts
                    VALUES ('ACCT-1', 'OWNER-1', 'VND', 500, 0)
                    """);

            var demo = new PaymentDemoAdmissionCapability(
                    UUID.randomUUID(), "OWNER-1", 1);

            jdbc.update("""
                    INSERT INTO payment_demo_sessions
                        (session_id, principal_id, max_attempts)
                    VALUES (?, ?, ?)
                    """, demo.sessionId(), demo.principalId(),
                    demo.maxAttempts());

            var first = command("ORD-DEMO-1");
            var second = command("ORD-DEMO-2");

            // Wrong capability principal must fail before Gate.
            var wrongPrincipal = new PaymentDemoAdmissionCapability(
                    demo.sessionId(), "OWNER-OTHER", 1);

            assertThatThrownBy(() -> tx.execute(s ->
                    service.captureWithGate(
                            first, grant(first), null, wrongPrincipal)))
                    .isInstanceOf(PaymentException.class);

            // An unprovisioned session cannot admit a Capture.
            var wrongSession = new PaymentDemoAdmissionCapability(
                    UUID.randomUUID(), demo.principalId(), 1);

            assertThatThrownBy(() -> tx.execute(s ->
                    service.captureWithGate(
                            first, grant(first), null, wrongSession)))
                    .isInstanceOf(PaymentException.class);

            // Capability cannot override the verified Attempt identity.
            var wrongHash = new CanonicalCaptureService.VerifiedAttempt(
                    first.ownerPrincipalId(), "b".repeat(64), 1);

            assertThatThrownBy(() -> tx.execute(s ->
                    service.captureWithGate(first, wrongHash, null, demo)))
                    .isInstanceOf(PaymentException.class);

            org.mockito.Mockito.verifyNoInteractions(gate);

            assertEmptyCaptureState(jdbc);

            // Force rollback after the complete local Capture write set.
            tx.executeWithoutResult(s -> {
                var result = service.captureWithGate(
                        first, grant(first), null, demo);

                assertThat(result).isNotNull();
                assertThat(count(jdbc, "payment_demo_capture_admissions")).isOne();
                assertThat(count(jdbc, "payment_attempts")).isOne();
                assertThat(count(jdbc, "operation_journal")).isOne();
                assertThat(count(jdbc, "payment_journal_proof_history")).isOne();
                assertThat(count(jdbc, "payment_evidence_delivery")).isOne();

                assertThat(balance(jdbc))
                        .isEqualByComparingTo("400.00");

                s.setRollbackOnly();
            });

            assertEmptyCaptureState(jdbc);

            verify(gate, times(1)).requireAccepted(
                    eq(first), any(UUID.class), any(UUID.class));
            verifyNoMoreInteractions(gate);

            // Retry after local rollback can reuse the unconsumed slot.
            org.mockito.Mockito.clearInvocations(gate);

            var committed = tx.execute(s ->
                    service.captureWithGate(first, grant(first), null, demo));
            assertDurableAdmission(effects, jdbc, demo);

            assertThat(committed).isNotNull();

            assertThat(count(jdbc, "payment_demo_capture_admissions")).isOne();
            assertThat(count(jdbc, "payment_evidence_delivery")).isOne();
            assertThat(count(jdbc, "payment_attempts")).isOne();
            assertThat(count(jdbc, "operation_journal")).isOne();
            assertThat(count(jdbc, "payment_journal_proof_history")).isOne();

            var repeated = tx.execute(s ->
                    service.captureWithGate(first, grant(first), null, demo));

            assertThat(repeated).isEqualTo(committed);

            assertThatThrownBy(() -> tx.execute(s ->
                    service.captureWithGate(second, grant(second), null, demo)))
                    .isInstanceOf(PaymentException.class)
                    .hasMessageContaining("cap exhausted");

            verify(gate, times(1)).requireAccepted(
                    eq(first), any(UUID.class), any(UUID.class));
            verifyNoMoreInteractions(gate);

            assertThat(count(jdbc, "payment_demo_capture_admissions")).isOne();
            assertThat(count(jdbc, "payment_evidence_delivery")).isOne();
            assertThat(count(jdbc, "payment_attempts")).isOne();
            assertThat(count(jdbc, "operation_journal")).isOne();
            assertThat(count(jdbc, "payment_journal_proof_history")).isOne();

            assertThat(jdbc.queryForObject("""
                    SELECT balance FROM mock_accounts
                    WHERE account_id = 'ACCT-1'
                    """, BigDecimal.class))
                    .isEqualByComparingTo("400.00");
        }
    }

    @Test
    void concurrentDistinctCapturesCannotExceedLastSlot() throws Exception {
        try (var database = new PostgreSQLContainer<>("postgres:16-alpine")) {
            database.start();

            var ds = new DriverManagerDataSource(
                    database.getJdbcUrl(),
                    database.getUsername(),
                    database.getPassword());

            Flyway.configure().dataSource(ds).load().migrate();

            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
            var mode = new PaymentWriteModeRepository(jdbc);
            var effects = new PaymentEffectRepository(jdbc, mode);
            var replay = new CanonicalCaptureReplayRepository(
                    jdbc, new ObjectMapper());
            var gate = mock(PaymentOrderGateClient.class);
            var service = new CanonicalCaptureService(effects, replay, gate);

            tx.executeWithoutResult(s -> mode.cutOverToCanonical());

            jdbc.update("""
                    INSERT INTO mock_accounts
                    VALUES ('ACCT-1', 'OWNER-1', 'VND', 500, 0)
                    """);

            var demo = new PaymentDemoAdmissionCapability(
                    UUID.randomUUID(), "OWNER-1", 1);

            jdbc.update("""
                    INSERT INTO payment_demo_sessions
                        (session_id, principal_id, max_attempts)
                    VALUES (?, ?, ?)
                    """, demo.sessionId(), demo.principalId(),
                    demo.maxAttempts());

            var first = command("ORD-CONCURRENT-1");
            var second = command("ORD-CONCURRENT-2");

            var firstAtGate = new java.util.concurrent.CountDownLatch(1);
            var releaseGate = new java.util.concurrent.CountDownLatch(1);
            var secondStarted = new java.util.concurrent.CountDownLatch(1);

            var firstPid = new java.util.concurrent.atomic.AtomicInteger();
            var secondPid = new java.util.concurrent.atomic.AtomicInteger();

            org.mockito.Mockito.doAnswer(invocation -> {
                firstAtGate.countDown();

                assertThat(releaseGate.await(
                        20, java.util.concurrent.TimeUnit.SECONDS))
                        .as("First Gate released by test")
                        .isTrue();

                return null;
            }).when(gate).requireAccepted(
                    eq(first), any(UUID.class), any(UUID.class));

            var executor = java.util.concurrent.Executors
                    .newFixedThreadPool(2);

            try {
                var firstResult = executor.submit(() -> tx.execute(s -> {
                    firstPid.set(jdbc.queryForObject(
                            "SELECT pg_backend_pid()", Integer.class));

                    return service.captureWithGate(
                            first, grant(first), null, demo);
                }));

                assertThat(firstAtGate.await(
                        10, java.util.concurrent.TimeUnit.SECONDS))
                        .as("First Capture holds its transaction at Gate")
                        .isTrue();

                var secondResult = executor.submit(() -> tx.execute(s -> {
                    secondPid.set(jdbc.queryForObject(
                            "SELECT pg_backend_pid()", Integer.class));

                    secondStarted.countDown();

                    return service.captureWithGate(
                            second, grant(second), null, demo);
                }));

                assertThat(secondStarted.await(
                        10, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();

                assertThat(secondPid.get()).isNotEqualTo(firstPid.get());

                long deadline = System.nanoTime()
                        + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

                boolean blocked = false;

                while (System.nanoTime() < deadline) {
                    blocked = Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT ? = ANY(pg_blocking_pids(?))
                            """, Boolean.class,
                            firstPid.get(), secondPid.get()));

                    if (blocked) {
                        break;
                    }

                    java.util.concurrent.TimeUnit.MILLISECONDS.sleep(25);
                }

                assertThat(blocked)
                        .as("Second Capture blocked by first PostgreSQL transaction")
                        .isTrue();

                assertThat(secondResult.isDone()).isFalse();

                verify(gate, times(1)).requireAccepted(
                        eq(first), any(UUID.class), any(UUID.class));
                verifyNoMoreInteractions(gate);

                releaseGate.countDown();

                assertThat(firstResult.get(
                        10, java.util.concurrent.TimeUnit.SECONDS))
                        .isNotNull();

                assertThatThrownBy(() -> secondResult.get(
                        10, java.util.concurrent.TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(PaymentException.class)
                        .satisfies(error -> assertThat(error.getCause()).hasMessageContaining("cap exhausted"));

                verify(gate, times(1)).requireAccepted(
                        eq(first), any(UUID.class), any(UUID.class));
                verifyNoMoreInteractions(gate);

                assertThat(count(jdbc, "payment_demo_capture_admissions")).isOne();
                assertThat(count(jdbc, "payment_attempts")).isOne();
                assertThat(count(jdbc, "payment_obligations")).isOne();
                assertThat(count(jdbc, "operation_journal")).isOne();
                assertThat(count(jdbc, "payment_journal_proof_history")).isOne();
                assertThat(count(jdbc, "payment_evidence_delivery")).isOne();

                assertThat(jdbc.queryForObject("""
                        SELECT order_id
                        FROM payment_demo_capture_admissions
                        """, String.class)).isEqualTo(first.orderId());

                assertThat(jdbc.queryForObject("""
                        SELECT admission_slot
                        FROM payment_demo_capture_admissions
                        """, Integer.class)).isOne();

                assertThat(balance(jdbc))
                        .isEqualByComparingTo("400.00");

            } finally {
                releaseGate.countDown();
                executor.shutdownNow();
                assertThat(executor.awaitTermination(
                        15, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
            }
        }
    }

    @Test
    void invalidPersistedProofRollsBackEntireCapture() {
        try (var database = new PostgreSQLContainer<>("postgres:16-alpine")) {
            database.start();

            var ds = new DriverManagerDataSource(
                    database.getJdbcUrl(),
                    database.getUsername(),
                    database.getPassword());

            Flyway.configure().dataSource(ds).load().migrate();

            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
            var mode = new PaymentWriteModeRepository(jdbc);
            var effects = new PaymentEffectRepository(jdbc, mode);
            var replay = new CanonicalCaptureReplayRepository(
                    jdbc, new ObjectMapper());
            var gate = mock(PaymentOrderGateClient.class);
            var service = new CanonicalCaptureService(effects, replay, gate);

            tx.executeWithoutResult(s -> mode.cutOverToCanonical());

            jdbc.update("""
                    INSERT INTO mock_accounts
                    VALUES ('ACCT-1', 'OWNER-1', 'VND', 500, 0)
                    """);

            var demo = new PaymentDemoAdmissionCapability(
                    UUID.randomUUID(), "OWNER-1", 1);

            jdbc.update("""
                    INSERT INTO payment_demo_sessions
                        (session_id, principal_id, max_attempts)
                    VALUES (?, ?, ?)
                    """, demo.sessionId(), demo.principalId(),
                    demo.maxAttempts());

            var first = command("ORD-PROOF-NEGATIVE");

            // Test-only corruption at INSERT, inside disposable PostgreSQL.
            for (String mutation : java.util.List.of(
                    "NEW.evidence_hash := repeat('0', 64);",
                    "NEW.result := jsonb_set(NEW.result, '{paymentId}', to_jsonb('WRONG-PAYMENT'::text));")) {

                jdbc.execute("""
                        CREATE OR REPLACE FUNCTION test_corrupt_capture_proof()
                        RETURNS trigger LANGUAGE plpgsql AS $body$
                        BEGIN
                        """ + mutation + """
                            RETURN NEW;
                        END;
                        $body$
                        """);

                jdbc.execute("""
                        CREATE TRIGGER test_corrupt_capture_proof
                        BEFORE INSERT ON payment_journal_proof_history
                        FOR EACH ROW
                        EXECUTE FUNCTION test_corrupt_capture_proof()
                        """);

                try {
                    assertThatThrownBy(() -> tx.execute(s ->
                            service.captureWithGate(
                                    first, grant(first), null, demo)))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage("Invalid persisted demo Capture proof");

                    assertEmptyCaptureState(jdbc);

                    verify(gate, times(1)).requireAccepted(
                            eq(first), any(UUID.class), any(UUID.class));
                    verifyNoMoreInteractions(gate);

                } finally {
                    jdbc.execute("""
                            DROP TRIGGER test_corrupt_capture_proof
                            ON payment_journal_proof_history
                            """);

                    jdbc.execute("""
                            DROP FUNCTION test_corrupt_capture_proof()
                            """);
                }

                org.mockito.Mockito.clearInvocations(gate);
            }

            // Positive control: identical command succeeds without corruption.
            var committed = tx.execute(s ->
                    service.captureWithGate(first, grant(first), null, demo));
            assertDurableAdmission(effects, jdbc, demo);

            assertThat(committed).isNotNull();
            assertThat(count(jdbc, "payment_demo_capture_admissions")).isOne();
            assertThat(count(jdbc, "payment_attempts")).isOne();
            assertThat(count(jdbc, "payment_obligations")).isOne();
            assertThat(count(jdbc, "operation_journal")).isOne();
            assertThat(count(jdbc, "payment_journal_proof_history")).isOne();
            assertThat(count(jdbc, "payment_evidence_delivery")).isOne();
            assertThat(balance(jdbc)).isEqualByComparingTo("400.00");

            verify(gate, times(1)).requireAccepted(
                    eq(first), any(UUID.class), any(UUID.class));
            verifyNoMoreInteractions(gate);
        }
    }

    @Test
    void durableReaderRejectsHistoricalAndCorruptedProof() {
        String dbName = "gate_payment_0123456789abcdef0123456789abcdef";

        try (var database = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName(dbName)
                .withUsername("fixture_0123456789abcdef")) {

            database.start();

            var probe = new JdbcTemplate(new DriverManagerDataSource(
                    database.getJdbcUrl(),
                    database.getUsername(),
                    database.getPassword()));

            probe.execute("REVOKE CONNECT ON DATABASE "
                    + dbName + " FROM PUBLIC");

            String cluster = probe.queryForObject(
                    "SELECT system_identifier::text FROM pg_control_system()",
                    String.class);

            long databaseId = probe.queryForObject(
                    "SELECT oid FROM pg_database WHERE datname=current_database()",
                    Long.class);

            long owner = probe.queryForObject(
                    "SELECT oid FROM pg_roles WHERE rolname=current_user",
                    Long.class);

            var ds = new PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase(
                    database.getFirstMappedPort(),
                    dbName, database.getUsername(), database.getPassword(),
                    cluster, databaseId, owner,
                    UUID.randomUUID(), "OWNER-1", 2);

            Flyway.configure().dataSource(ds).load().migrate();

            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
            var mode = new PaymentWriteModeRepository(jdbc);
            var effects = new PaymentEffectRepository(jdbc, mode);
            var replay = new CanonicalCaptureReplayRepository(
                    jdbc, new ObjectMapper());
            var gate = mock(PaymentOrderGateClient.class);
            var service = new CanonicalCaptureService(effects, replay, gate);

            tx.executeWithoutResult(s -> mode.cutOverToCanonical());

            jdbc.update("""
                    INSERT INTO mock_accounts
                    VALUES ('ACCT-1', 'OWNER-1', 'VND', 500, 0)
                    """);

            var historical = command("ORD-HISTORICAL");

            var historicalResult = tx.execute(s ->
                    service.captureWithGate(
                            historical, grant(historical), null));

            assertThat(historicalResult).isNotNull();

            UUID historicalJournal = jdbc.queryForObject("""
                    SELECT journal_id
                    FROM payment_journal_proof_history
                    WHERE command_id = ?
                    """, UUID.class, historical.commandId());

            assertThat(count(jdbc, "payment_demo_capture_admissions"))
                    .isZero();

            var demo = ds.capability();

            jdbc.update("""
                    INSERT INTO payment_demo_sessions
                        (session_id, principal_id, max_attempts)
                    VALUES (?, ?, ?)
                    """, demo.sessionId(), demo.principalId(),
                    demo.maxAttempts());

            assertThat(effects.hasValidatedDemoCaptureAdmission(
                    historicalJournal, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .isFalse();

            var admitted = command("ORD-ADMITTED");

            var admittedResult = tx.execute(s ->
                    service.captureWithGate(
                            admitted, grant(admitted), null, demo));

            assertThat(admittedResult).isNotNull();

            assertDurableAdmission(effects, jdbc, demo);

            UUID journal = jdbc.queryForObject("""
                    SELECT journal_id
                    FROM payment_demo_capture_admissions
                    """, UUID.class);

            org.mockito.Mockito.clearInvocations(gate);

            // Exact replay must be scoped to the persisted demo session.
            assertThat(replay.replayForDemo(
                    admitted, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .contains(admittedResult);

            assertThat(replay.replayForDemo(
                    command("ORD-NOT-ADMITTED"), demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .isEmpty();

            assertThatThrownBy(() -> replay.replayForDemo(
                    historical, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .isInstanceOf(PaymentException.class);

            assertThatThrownBy(() -> replay.replayForDemo(
                    admitted, UUID.randomUUID(),
                    demo.principalId(), demo.maxAttempts()))
                    .isInstanceOf(PaymentException.class);

            assertThatThrownBy(() -> replay.replayForDemo(
                    admitted, demo.sessionId(),
                    "WRONG-OWNER", demo.maxAttempts()))
                    .isInstanceOf(PaymentException.class);

            assertThatThrownBy(() -> replay.replayForDemo(
                    admitted, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts() + 1))
                    .isInstanceOf(PaymentException.class);

            // Exercise the replay path inside the effect transaction.
            var replayed = tx.execute(status ->
                    service.captureWithGate(
                            admitted, grant(admitted), null, demo));

            assertThat(replayed).isEqualTo(admittedResult);

            assertThatThrownBy(() -> tx.execute(status ->
                    service.captureWithGate(
                            historical, grant(historical), null, demo)))
                    .isInstanceOf(PaymentException.class);

            assertThat(count(jdbc, "payment_demo_capture_admissions"))
                    .isOne();

            assertThat(balance(jdbc)).isEqualByComparingTo("300.00");

            verifyNoMoreInteractions(gate);

            // Real admitted Capture must pass startup queue validation.
            ds.verifyQueue(effects);

            // A historical Capture has a real proof but no demo admission.
            try {
                assertThat(jdbc.update("""
                        INSERT INTO payment_evidence_delivery
                            (delivery_id, journal_id, correlation_id, state,
                             next_action, next_attempt_at)
                        VALUES (?, ?, 'historical-negative',
                                'PENDING', 'POST', clock_timestamp())
                        """, historicalJournal, historicalJournal)).isOne();

                assertThatThrownBy(() -> ds.verifyQueue(effects))
                        .isInstanceOf(IllegalStateException.class);
            } finally {
                jdbc.update("""
                        DELETE FROM payment_evidence_delivery
                        WHERE journal_id = ?
                        """, historicalJournal);
            }

            ds.verifyQueue(effects);

            for (String mutation : java.util.List.of(
                    "evidence_hash = repeat('0', 64)",
                    "result = jsonb_set(result, '{paymentId}', to_jsonb('WRONG-PAYMENT'::text))")) {

                tx.executeWithoutResult(status -> {
                    // Disposable database only; all changes roll back.
                    status.setRollbackOnly();

                    jdbc.execute("""
                            ALTER TABLE payment_journal_proof_history
                            DISABLE TRIGGER USER
                            """);

                    assertThat(jdbc.update("""
                            UPDATE payment_journal_proof_history
                            SET
                            """ + mutation + " WHERE journal_id = ?",
                            journal)).isOne();

                    assertThat(effects.hasValidatedDemoCaptureAdmission(
                            journal, demo.sessionId(),
                            demo.principalId(), demo.maxAttempts()))
                            .isFalse();

                    assertThatThrownBy(() -> ds.verifyQueue(effects))
                            .isInstanceOf(IllegalStateException.class);
                });

                // The original proof and triggers must be restored.
                assertDurableAdmission(effects, jdbc, demo);
                ds.verifyQueue(effects);
            }

            assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                    jdbc.update("""
                            UPDATE payment_journal_proof_history
                            SET evidence_hash = evidence_hash
                            WHERE journal_id = ?
                            """, journal)))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);

            assertDurableAdmission(effects, jdbc, demo);

            assertThat(count(jdbc, "payment_demo_capture_admissions"))
                    .isOne();

            assertThat(count(jdbc, "payment_attempts")).isEqualTo(2);
            assertThat(count(jdbc, "payment_obligations")).isEqualTo(2);
            assertThat(count(jdbc, "operation_journal")).isEqualTo(2);
            assertThat(count(jdbc, "payment_journal_proof_history"))
                    .isEqualTo(2);
            assertThat(count(jdbc, "payment_evidence_delivery")).isOne();

            assertThat(balance(jdbc)).isEqualByComparingTo("300.00");

            assertDemoClaimFencing(effects, jdbc, tx, demo);

            verifyNoMoreInteractions(gate);
        }
    }

    @Test
    void multipleOrdersShareBalanceAndBoundedAdmissionWithoutReset() {
        try (var database = new PostgreSQLContainer<>("postgres:16-alpine")) {
            database.start();

            var ds = new DriverManagerDataSource(
                    database.getJdbcUrl(),
                    database.getUsername(),
                    database.getPassword());

            Flyway.configure().dataSource(ds).load().migrate();

            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new JdbcTransactionManager(ds));
            var mode = new PaymentWriteModeRepository(jdbc);
            var effects = new PaymentEffectRepository(jdbc, mode);
            var replay = new CanonicalCaptureReplayRepository(
                    jdbc, new ObjectMapper());
            var gate = mock(PaymentOrderGateClient.class);
            var service = new CanonicalCaptureService(effects, replay, gate);

            tx.executeWithoutResult(s -> mode.cutOverToCanonical());

            jdbc.update("""
                    INSERT INTO mock_accounts
                    VALUES ('ACCT-1', 'OWNER-1', 'VND', 250, 0)
                    """);

            var demo = new PaymentDemoAdmissionCapability(
                    UUID.randomUUID(), "OWNER-1", 3);

            jdbc.update("""
                    INSERT INTO payment_demo_sessions
                        (session_id, principal_id, max_attempts)
                    VALUES (?, ?, ?)
                    """, demo.sessionId(), demo.principalId(),
                    demo.maxAttempts());

            var first = command("ORD-MULTI-1");
            var second = command("ORD-MULTI-2");
            var third = command("ORD-MULTI-3");
            var fourth = command("ORD-MULTI-4");

            var firstResult = tx.execute(s ->
                    service.captureWithGate(
                            first, grant(first), null, demo));

            assertThat(firstResult.path("status").asText())
                    .isEqualTo("SUCCEEDED");
            assertThat(balance(jdbc)).isEqualByComparingTo("150.00");

            var secondResult = tx.execute(s ->
                    service.captureWithGate(
                            second, grant(second), null, demo));

            assertThat(secondResult.path("status").asText())
                    .isEqualTo("SUCCEEDED");
            assertThat(balance(jdbc)).isEqualByComparingTo("50.00");

            var thirdResult = tx.execute(s ->
                    service.captureWithGate(
                            third, grant(third), null, demo));

            assertThat(thirdResult.path("status").asText())
                    .isEqualTo("FAILED");
            assertThat(balance(jdbc)).isEqualByComparingTo("50.00");

            assertThat(count(jdbc, "payment_demo_sessions"))
                    .isOne();

            assertThat(count(jdbc, "payment_demo_capture_admissions"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_attempts"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_obligations"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "operation_journal"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_journal_proof_history"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_evidence_delivery"))
                    .isEqualTo(3);

            assertThat(jdbc.queryForList("""
                    SELECT admission_slot
                    FROM payment_demo_capture_admissions
                    ORDER BY admission_slot
                    """, Integer.class))
                    .containsExactly(1, 2, 3);

            var journals = jdbc.queryForList("""
                    SELECT journal_id
                    FROM payment_demo_capture_admissions
                    ORDER BY admission_slot
                    """, UUID.class);

            for (UUID journal : journals) {
                assertThat(effects.hasValidatedDemoCaptureAdmission(
                        journal, demo.sessionId(),
                        demo.principalId(), demo.maxAttempts()))
                        .isTrue();
            }

            org.mockito.Mockito.clearInvocations(gate);

            assertThat(replay.replayForDemo(
                    first, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .contains(firstResult);

            assertThat(replay.replayForDemo(
                    second, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .contains(secondResult);

            assertThat(replay.replayForDemo(
                    third, demo.sessionId(),
                    demo.principalId(), demo.maxAttempts()))
                    .contains(thirdResult);

            assertThatThrownBy(() -> tx.execute(s ->
                    service.captureWithGate(
                            fourth, grant(fourth), null, demo)))
                    .isInstanceOf(PaymentException.class);

            verifyNoMoreInteractions(gate);

            assertThat(count(jdbc, "payment_demo_capture_admissions"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_attempts"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_obligations"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "operation_journal"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_journal_proof_history"))
                    .isEqualTo(3);

            assertThat(count(jdbc, "payment_evidence_delivery"))
                    .isEqualTo(3);

            assertThat(balance(jdbc)).isEqualByComparingTo("50.00");
        }
    }

    private static void assertDemoClaimFencing(
            PaymentEffectRepository effects,
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            PaymentDemoAdmissionCapability demo) {

        var claims = new com.example.orderworkflow.payment.repository
                .PaymentEvidenceDeliveryClaims(jdbc);

        var claimed = tx.execute(s -> claims.claimNext(
                com.example.orderworkflow.payment.repository
                        .PaymentEvidenceDeliveryClaims.Queue.DUE));

        var claim = claimed.orElseThrow();

        var envelope = effects.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts());

        assertThat(envelope).isPresent();

        assertThat(effects.findDemoDeliveryEnvelope(
                claim, UUID.randomUUID(),
                demo.principalId(), demo.maxAttempts()))
                .isEmpty();

        assertThat(effects.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                "WRONG-OWNER", demo.maxAttempts()))
                .isEmpty();

        assertThat(effects.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts() + 1))
                .isEmpty();

        var wrongToken = new com.example.orderworkflow.payment.repository
                .PaymentEvidenceDeliveryClaims.Claim(
                        claim.deliveryId(), UUID.randomUUID(),
                        claim.correlationId(), claim.action(),
                        claim.attemptCount(), claim.leaseUntil());

        assertThat(effects.findDemoDeliveryEnvelope(
                wrongToken, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isEmpty();

        var wrongAction = new com.example.orderworkflow.payment.repository
                .PaymentEvidenceDeliveryClaims.Claim(
                        claim.deliveryId(), claim.token(),
                        claim.correlationId(),
                        com.example.orderworkflow.payment.repository
                                .PaymentEvidenceDeliveryClaims.Action.GET,
                        claim.attemptCount(), claim.leaseUntil());

        assertThat(effects.findDemoDeliveryEnvelope(
                wrongAction, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isEmpty();

        var wrongDelivery = new com.example.orderworkflow.payment.repository
                .PaymentEvidenceDeliveryClaims.Claim(
                        UUID.randomUUID(), claim.token(),
                        claim.correlationId(), claim.action(),
                        claim.attemptCount(), claim.leaseUntil());

        assertThat(effects.findDemoDeliveryEnvelope(
                wrongDelivery, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isEmpty();

        // Wait for actual database lease expiry; no queue state edits.
        org.awaitility.Awaitility.await()
                .atMost(java.time.Duration.ofSeconds(25))
                .pollInterval(java.time.Duration.ofMillis(200))
                .until(() -> Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT lease_until <= clock_timestamp()
                        FROM payment_evidence_delivery
                        WHERE delivery_id = ?
                        """, Boolean.class, claim.deliveryId())));

        assertThat(effects.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isEmpty();

        var restartedClaims = new com.example.orderworkflow.payment.repository
                .PaymentEvidenceDeliveryClaims(jdbc);

        var restartedEffects = new PaymentEffectRepository(
                jdbc, new PaymentWriteModeRepository(jdbc));

        var reclaimed = tx.execute(s -> restartedClaims.claimNext(
                com.example.orderworkflow.payment.repository
                        .PaymentEvidenceDeliveryClaims.Queue.EXPIRED));

        var next = reclaimed.orElseThrow();

        assertThat(next.deliveryId()).isEqualTo(claim.deliveryId());
        assertThat(next.token()).isNotEqualTo(claim.token());
        assertThat(next.attemptCount())
                .isEqualTo(claim.attemptCount() + 1);

        assertThat(restartedEffects.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isEmpty();

        assertThat(restartedEffects.findDemoDeliveryEnvelope(
                next, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isEqualTo(envelope);
    }

    private static void assertDurableAdmission(
            PaymentEffectRepository effects,
            JdbcTemplate jdbc,
            PaymentDemoAdmissionCapability demo) {

        UUID journalId = jdbc.queryForObject("""
                SELECT journal_id
                FROM payment_demo_capture_admissions
                """, UUID.class);

        assertThat(journalId).isNotNull();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                journalId, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isTrue();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                UUID.randomUUID(), demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isFalse();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                journalId, UUID.randomUUID(),
                demo.principalId(), demo.maxAttempts()))
                .isFalse();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                journalId, demo.sessionId(),
                "WRONG-OWNER", demo.maxAttempts()))
                .isFalse();

        int wrongCap = demo.maxAttempts() == 100
                ? 99 : demo.maxAttempts() + 1;

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                journalId, demo.sessionId(),
                demo.principalId(), wrongCap))
                .isFalse();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                journalId, demo.sessionId(),
                demo.principalId(), 0))
                .isFalse();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                journalId, demo.sessionId(),
                demo.principalId(), 101))
                .isFalse();

        assertThat(effects.hasValidatedDemoCaptureAdmission(
                null, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .isFalse();
    }

    private static void assertEmptyCaptureState(JdbcTemplate jdbc) {
        assertThat(count(jdbc, "payment_demo_capture_admissions")).isZero();
        assertThat(count(jdbc, "payment_attempts")).isZero();
        assertThat(count(jdbc, "payment_obligations")).isZero();
        assertThat(count(jdbc, "operation_journal")).isZero();
        assertThat(count(jdbc, "payment_journal_proof_history")).isZero();
        assertThat(count(jdbc, "payment_evidence_delivery")).isZero();
        assertThat(count(jdbc, "payment_demo_sessions")).isOne();
        assertThat(balance(jdbc)).isEqualByComparingTo("500.00");
    }

    private static BigDecimal balance(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                SELECT balance FROM mock_accounts
                WHERE account_id = 'ACCT-1'
                """, BigDecimal.class);
    }

    private static CanonicalCaptureCommand command(String orderId) {
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();

        return new CanonicalCaptureCommand(
                UUID.randomUUID(), "trace",
                UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64),
                orderId, obligation, attempt,
                "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
    }

    private static CanonicalCaptureService.VerifiedAttempt grant(
            CanonicalCaptureCommand command) {
        return new CanonicalCaptureService.VerifiedAttempt(
                command.ownerPrincipalId(), command.payloadHash(), 1);
    }

    private static int count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM " + table, Integer.class);
    }
}