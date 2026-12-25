package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.flywaydb.core.Flyway;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.HandlerInterceptor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.example.orderworkflow.payment.api.PaymentDtos.CaptureRequest;
import com.example.orderworkflow.payment.api.PaymentDtos.CaptureResponse;
import com.example.orderworkflow.payment.api.PaymentDtos.ErrorResponse;
import com.example.orderworkflow.payment.api.PaymentController;
import com.example.orderworkflow.payment.api.PaymentErrorHandler;
import com.example.orderworkflow.payment.repository.CaptureRepository;
import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.example.orderworkflow.payment.repository.RefundQueryRepository;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.CanonicalRefundService;
import com.example.orderworkflow.payment.service.PaymentCaptureService;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalCaptureService;
import com.example.orderworkflow.payment.service.PaymentException;
import com.example.orderworkflow.payment.service.PaymentOrderGateClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;

@Testcontainers
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.health.rabbit.enabled=false",
                "PAYMENT_INTERNAL_ORDER_TOKEN=" + PaymentCaptureIntegrationTests.ORDER_TOKEN})
class PaymentCaptureIntegrationTests {
    static final String ORDER_TOKEN = "payment_order_credential_for_integration_test_only";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payment_db")
            .withUsername("payment")
            .withPassword("payment");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ApplicationContext application;

    @BeforeEach
    void clearCaptures() {
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        // Reset only the dedicated Testcontainers database, with the trigger restored before commit.
        transaction.executeWithoutResult(status -> {
            jdbc.execute("ALTER TABLE payment_legacy_capture_guards DISABLE TRIGGER payment_legacy_capture_guards_immutable");
            jdbc.update("DELETE FROM payment_legacy_capture_guards");
            jdbc.update("DELETE FROM captures");
            jdbc.execute("ALTER TABLE payment_legacy_capture_guards ENABLE TRIGGER payment_legacy_capture_guards_immutable");
        });
    }

    @Test
    void upgradePreservesEveryLegacyCaptureAndBackfillsGuards() throws Exception {
        String schema = "legacy_capture_upgrade";
        var flyway = Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema);
        flyway.target("1").load().migrate();
        String separator = POSTGRES.getJdbcUrl().contains("?") ? "&" : "?";
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl() + separator + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());
        var legacy = new JdbcTemplate(source);
        List<String> statuses = List.of("SUCCEEDED", "FAILED", "UNKNOWN", "IN_PROGRESS");
        for (String status : statuses) {
            String orderId = "ORDER-" + status;
            insertLegacy(legacy, orderId, status);
            // Freeze the V001-era preimage independently of the implementation under test.
            String preimage = String.join("\n", "CAPTURE", "legacy-command", orderId, "100.00", "VND", "legacy-trace");
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(preimage.getBytes(StandardCharsets.UTF_8)));
            legacy.update("UPDATE captures SET payload_hash = ? WHERE order_id = ?", hash, orderId);
        }
        var captures = legacy.queryForList("SELECT to_jsonb(c)::text FROM captures c ORDER BY order_id", String.class);
        var installedV001 = legacy.queryForMap("SELECT script, checksum FROM flyway_schema_history WHERE version = '001'");

        var upgraded = flyway.target("2").load();
        upgraded.migrate();
        upgraded.validate();

        assertThat(legacy.queryForList("SELECT to_jsonb(c)::text FROM captures c ORDER BY order_id", String.class))
                .isEqualTo(captures);
        assertThat(legacy.queryForMap("SELECT script, checksum FROM flyway_schema_history WHERE version = '001'"))
                .isEqualTo(installedV001);
        assertThat(legacy.queryForList("""
                SELECT order_id FROM payment_legacy_capture_guards
                WHERE reason_code = 'LEGACY_CAPTURE_UNRECONCILED' AND recorded_at IS NOT NULL
                """, String.class)).containsExactlyInAnyOrderElementsOf(statuses.stream().map(s -> "ORDER-" + s).toList());
        assertThat(legacy.queryForObject("SELECT to_regclass('payment_ledger') IS NULL", Boolean.class)).isTrue();
        assertThatThrownBy(() -> legacy.update("DELETE FROM captures WHERE order_id = 'ORDER-SUCCEEDED'"))
                .isInstanceOf(DataIntegrityViolationException.class);

        var canonicalSchema = flyway.target("7").load();
        canonicalSchema.migrate();
        canonicalSchema.validate();
        assertThat(legacy.queryForList("SELECT to_jsonb(c)::text FROM captures c ORDER BY order_id", String.class))
                .isEqualTo(captures);
        assertThat(legacy.queryForMap("SELECT script, checksum FROM flyway_schema_history WHERE version = '001'"))
                .isEqualTo(installedV001);
        assertThat(legacy.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(legacy.queryForObject("SELECT count(*) FROM payment_obligations", Integer.class)).isZero();

        var legacyCapture = new PaymentCaptureService(new CaptureRepository(legacy), "SUCCEEDED");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        // After cutover, the legacy writer trigger rejects even an INSERT that would conflict.
        tx.executeWithoutResult(status -> new PaymentWriteModeRepository(legacy).cutOverToCanonical());
        for (String status : statuses) {
            String orderId = "ORDER-" + status;
            String key = "payment:capture:" + orderId + ":v1";
            var saved = legacyCapture.getByIdempotencyKey(key);
            var repeat = new CaptureRequest("legacy-command", orderId, "100.00", "VND", "legacy-trace");
            assertThat(saved.status()).isEqualTo(status);
            CaptureResponse replay = tx.execute(transaction -> legacyCapture.capture(repeat, key));
            assertThat(replay).isEqualTo(saved);
        }
        var changed = new CaptureRequest("legacy-command", "ORDER-SUCCEEDED", "101.00", "VND", "legacy-trace");
        assertThatThrownBy(() -> tx.execute(transaction ->
                legacyCapture.capture(changed, "payment:capture:ORDER-SUCCEEDED:v1")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(legacy.queryForList("SELECT to_jsonb(c)::text FROM captures c ORDER BY order_id", String.class))
                .isEqualTo(captures);
        assertThat(legacy.queryForObject("SELECT count(*) FROM payment_legacy_capture_guards", Integer.class))
                .isEqualTo(statuses.size());
    }

    @Test
    void freshSchemaProtectsLegacyGuardsFromMutation() {
        insertLegacy(jdbc, "ORDER-IMMUTABLE", "SUCCEEDED");
        var guards = jdbc.queryForList("SELECT * FROM payment_legacy_capture_guards");
        for (String statement : List.of(
                "UPDATE payment_legacy_capture_guards SET recorded_at = now()",
                "DELETE FROM payment_legacy_capture_guards",
                "TRUNCATE payment_legacy_capture_guards")) {
            assertThatThrownBy(() -> jdbc.execute(statement)).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThat(jdbc.queryForList("SELECT * FROM payment_legacy_capture_guards")).isEqualTo(guards);
    }

    @Test
    void upgradeBlocksCanonicalEffectsWhenLegacyCaptureGuardWasLost() {
        String schema = "legacy_guard_missing";
        var database = migratedDatabase(schema, "4");
        var oldJdbc = new JdbcTemplate(database);
        insertLegacy(oldJdbc, "ORDER-LEGACY", "SUCCEEDED");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(oldJdbc);
        tx.executeWithoutResult(status -> mode.cutOverToCanonical());
        oldJdbc.update("DELETE FROM payment_legacy_capture_guards WHERE order_id = 'ORDER-LEGACY'");
        var captures = oldJdbc.queryForList("SELECT * FROM captures");

        var upgradedDatabase = migratedDatabase(schema, "5");
        var upgradedJdbc = new JdbcTemplate(upgradedDatabase);
        var upgradedTx = new TransactionTemplate(new DataSourceTransactionManager(upgradedDatabase));
        var effects = new PaymentEffectRepository(upgradedJdbc, new PaymentWriteModeRepository(upgradedJdbc));
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        var invocation = new PaymentEffectRepository.Invocation(UUID.randomUUID(), UUID.randomUUID(), "tx-legacy", 1);
        List<Runnable> operations = List.of(
                () -> effects.postCapture("ORDER-LEGACY", obligation, "OWNER", attempt, invocation),
                () -> effects.postRefund("ORDER-LEGACY", obligation, "OWNER", "REF-LEGACY", invocation),
                () -> effects.lockClosureScope("ORDER-LEGACY", obligation, "OWNER", attempt));
        for (Runnable operation : operations) {
            assertThatThrownBy(() -> upgradedTx.executeWithoutResult(status -> operation.run()))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Legacy Capture requires reconciliation");
        }
        assertThat(upgradedJdbc.queryForList("SELECT * FROM captures")).isEqualTo(captures);
        assertThat(upgradedJdbc.queryForObject("SELECT count(*) FROM payment_legacy_capture_guards", Integer.class))
                .isZero();
        for (String table : List.of("mock_accounts", "payment_obligations", "payment_attempts",
                "refund_obligations", "payment_ledger", "operation_journal", "closure_tombstones")) {
            assertThat(upgradedJdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
        upgradedTx.executeWithoutResult(status ->
                effects.lockClosureScope("ORDER-NEW", obligation, "OWNER", attempt));
        assertThat(upgradedJdbc.queryForObject("SELECT order_id FROM payment_obligations", String.class))
                .isEqualTo("ORDER-NEW");
    }

    @Test
    void freshSchemaRecordsLateLegacyGuardInSameTransactionAsCapture() {
        assertThat(guardCount("ORDER-NEW")).isZero();
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        transaction.executeWithoutResult(status -> {
            insertLegacy(jdbc, "ORDER-ROLLBACK", "UNKNOWN");
            assertThat(guardCount("ORDER-ROLLBACK")).isOne();
            status.setRollbackOnly();
        });
        assertThat(count()).isZero();
        assertThat(guardCount("ORDER-ROLLBACK")).isZero();

        assertThat(capture("ORDER-NEW", "100.00", "VND", "cmd-guard", "corr-guard").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(guardCount("ORDER-NEW")).isOne();
    }

    @Test
    void legacyWriterWinsBeforeCutoverAndItsGuardBlocksCanonicalWrites() throws Exception {
        var database = cutoverDatabase("legacy_writer_wins");
        var jdbc = new JdbcTemplate(database);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(jdbc);
        var cutoverPid = new CompletableFuture<Integer>();
        var pool = Executors.newSingleThreadExecutor();
        try {
            var cutover = tx.execute(status -> {
                insertLegacy(jdbc, "ORDER-LEGACY", "UNKNOWN");
                var waiter = pool.submit(() -> tx.executeWithoutResult(second -> {
                    cutoverPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    mode.cutOverToCanonical();
                }));
                awaitBlockedByCurrentTransaction(jdbc, cutoverPid.orTimeout(10, TimeUnit.SECONDS).join());
                return waiter;
            });
            cutover.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // A new repository and transaction manager have no in-memory state from cutover.
        var restartedMode = new PaymentWriteModeRepository(new JdbcTemplate(database));
        var restartedTx = new TransactionTemplate(new DataSourceTransactionManager(database));
        assertThatThrownBy(() -> restartedTx.executeWithoutResult(status ->
                restartedMode.requireCanonicalWriter("ORDER-LEGACY")))
                .isInstanceOf(IllegalStateException.class).hasMessage("Legacy Capture requires reconciliation");
        restartedTx.executeWithoutResult(status -> restartedMode.requireCanonicalWriter("ORDER-NEW"));
        assertThat(jdbc.queryForObject("SELECT mode FROM payment_write_mode", String.class)).isEqualTo("CANONICAL");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_legacy_capture_guards", Integer.class)).isOne();
        assertThatThrownBy(() -> jdbc.update("UPDATE payment_write_mode SET mode = 'LEGACY'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void cutoverWinsBeforeLegacyInsertAndRejectsTheStaleWriter() throws Exception {
        var database = cutoverDatabase("cutover_wins");
        var jdbc = new JdbcTemplate(database);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(jdbc);
        var writerPid = new CompletableFuture<Integer>();
        var pool = Executors.newSingleThreadExecutor();
        try {
            var staleWriter = tx.execute(status -> {
                mode.cutOverToCanonical();
                var waiter = pool.submit(() -> assertThatThrownBy(() -> tx.executeWithoutResult(second -> {
                    writerPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    insertLegacy(jdbc, "ORDER-STALE", "UNKNOWN");
                })).isInstanceOf(DataIntegrityViolationException.class)
                        .hasStackTraceContaining("Legacy payment writes are disabled"));
                awaitBlockedByCurrentTransaction(jdbc, writerPid.orTimeout(10, TimeUnit.SECONDS).join());
                return waiter;
            });
            staleWriter.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM captures", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_legacy_capture_guards", Integer.class)).isZero();
        tx.executeWithoutResult(status -> mode.requireCanonicalWriter("ORDER-STALE"));
    }

    @Test
    void cutoverRollsBackAndRequiresEveryLegacyGuard() {
        var database = cutoverDatabase("cutover_rollback");
        var jdbc = new JdbcTemplate(database);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(jdbc);
        assertThatThrownBy(() -> mode.requireCanonicalWriter("ORDER-NEW"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("active Payment transaction");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> mode.requireCanonicalWriter("ORDER-NEW")))
                .isInstanceOf(IllegalStateException.class).hasMessage("Canonical payment writes are disabled");
        tx.executeWithoutResult(status -> {
            mode.cutOverToCanonical();
            status.setRollbackOnly();
        });

        insertLegacy(jdbc, "ORDER-AFTER-ROLLBACK", "FAILED");
        jdbc.update("DELETE FROM payment_legacy_capture_guards WHERE order_id = 'ORDER-AFTER-ROLLBACK'");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> mode.cutOverToCanonical()))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("missing its guard");
        assertThat(jdbc.queryForObject("SELECT mode FROM payment_write_mode", String.class)).isEqualTo("LEGACY");
    }

    private static DriverManagerDataSource cutoverDatabase(String schema) {
        return migratedDatabase(schema, "3");
    }

    private static DriverManagerDataSource migratedDatabase(String schema, String version) {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).target(version).load().migrate();
        String separator = POSTGRES.getJdbcUrl().contains("?") ? "&" : "?";
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl() + separator + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Test
    void canonicalSchemaRejectsInvalidAccountGuardAndSuccessfulPointer() {
        var jdbc = new JdbcTemplate(migratedDatabase("canonical_shapes", "4"));
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 100, 0)");
        assertThatThrownBy(() -> jdbc.update("UPDATE mock_accounts SET balance = -1"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE mock_accounts SET balance = 'NaN'"))
                .isInstanceOf(DataIntegrityViolationException.class);

        var obligation = UUID.randomUUID();
        var guard = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_obligations (obligation_id, order_id, owner_principal_id, status)
                VALUES (?, 'ORDER-GUARD', 'OWNER-1', 'GUARD_ONLY')
                """, guard);
        assertThatThrownBy(() -> jdbc.update("UPDATE payment_obligations SET amount = 100 WHERE obligation_id = ?", guard))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertObligation(jdbc, obligation, "ORDER-1", "OTHER-OWNER"))
                .isInstanceOf(DataIntegrityViolationException.class);
        insertObligation(jdbc, obligation, "ORDER-1", "OWNER-1");
        var pending = insertAttempt(jdbc, obligation, 1, false);
        assertThatThrownBy(() -> setSuccessfulAttempt(jdbc, obligation, pending))
                .isInstanceOf(DataIntegrityViolationException.class);
        var success = insertAttempt(jdbc, obligation, 2, true);
        var other = UUID.randomUUID();
        insertObligation(jdbc, other, "ORDER-2", "OWNER-1");
        assertThatThrownBy(() -> setSuccessfulAttempt(jdbc, other, success))
                .isInstanceOf(DataIntegrityViolationException.class);
        setSuccessfulAttempt(jdbc, obligation, success);
    }

    @Test
    void refundRequiresPostedDebitAndCreditDoesNotReleaseDebitUniqueness() {
        var jdbc = new JdbcTemplate(migratedDatabase("canonical_ledger", "4"));
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 100, 0)");
        var obligation = UUID.randomUUID();
        insertObligation(jdbc, obligation, "ORDER-1", "OWNER-1");
        var success = insertAttempt(jdbc, obligation, 1, true);
        setSuccessfulAttempt(jdbc, obligation, success);
        String refund = """
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency, status, completed_at)
                VALUES ('REF-1', ?, ?, 'refund-key', repeat('b', 64), 'canonical-v1',
                    'ORDER_FAILED', 100, 'VND', 'SUCCEEDED', clock_timestamp())
                """;
        assertThatThrownBy(() -> jdbc.update(refund, obligation, success))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("refund_posted_debit_fk");

        String debit = """
                INSERT INTO payment_ledger (account_id, obligation_id, attempt_id, direction, amount, currency, operation_key)
                VALUES ('ACCT-1', ?, ?, 'DEBIT', 100, 'VND', ?)
                """;
        jdbc.update(debit, obligation, success, "debit-first");
        jdbc.update(refund, obligation, success);
        String credit = """
                INSERT INTO payment_ledger (account_id, obligation_id, refund_id, direction, amount, currency, operation_key)
                VALUES ('ACCT-1', ?, 'REF-1', 'CREDIT', 100, 'VND', ?)
                """;
        jdbc.update(credit, obligation, "credit-first");
        assertThatThrownBy(() -> jdbc.update(credit, obligation, "credit-duplicate"))
                .isInstanceOf(DataIntegrityViolationException.class);
        var otherAttempt = insertAttempt(jdbc, obligation, 2, true);
        assertThatThrownBy(() -> jdbc.update(debit, obligation, otherAttempt, "debit-second"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("payment_ledger_one_debit_per_obligation");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM payment_ledger WHERE direction = 'DEBIT'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");
    }

    @Test
    void tombstoneCanPrecedeAttemptButMustMatchFinalClosureIdentity() {
        var jdbc = new JdbcTemplate(migratedDatabase("canonical_closure", "4"));
        var obligation = UUID.randomUUID();
        var attempt = UUID.randomUUID();
        var command = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_obligations (obligation_id, order_id, owner_principal_id, status)
                VALUES (?, 'ORDER-CLOSURE', 'OWNER-1', 'GUARD_ONLY')
                """, obligation);
        jdbc.update("""
                INSERT INTO closure_journal (closure_id, idempotency_key, obligation_id, operation,
                    attempt_id, command_id, request_hash, status, closed_at)
                VALUES ('CLOSE-1', 'closure-key', ?, 'CAPTURE', ?, ?, repeat('c', 64), 'NO_EFFECT', clock_timestamp())
                """, obligation, attempt, command);
        String tombstone = """
                INSERT INTO closure_tombstones (closure_id, obligation_id, operation,
                    attempt_id, command_id, request_hash, closed_generation, no_effect_at)
                VALUES ('CLOSE-1', ?, 'CAPTURE', ?, ?, repeat('c', 64), 1, clock_timestamp())
                """;
        assertThatThrownBy(() -> jdbc.update(tombstone, obligation, UUID.randomUUID(), command))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(tombstone, obligation, attempt, command)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isZero();
        assertThatThrownBy(() -> jdbc.update("UPDATE closure_journal SET reason_code = 'CHANGED'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void ledgerAndSuccessfulResultsMustAgreeAtCommit() {
        var f = effectFixture("effect_ledger_commit", 200);
        var attempt = insertAttempt(f.jdbc(), f.obligation(), 1, false);
        String debit = """
                INSERT INTO payment_ledger (account_id, obligation_id, attempt_id, direction, amount, currency, operation_key)
                VALUES ('ACCT-1', ?, ?, 'DEBIT', 100, 'VND', ?)
                """;
        String succeed = """
                UPDATE payment_attempts SET status = 'SUCCEEDED', debit_evidence = 'POSTED',
                    completed_at = clock_timestamp() WHERE attempt_id = ?
                """;
        assertThatThrownBy(() -> f.tx().executeWithoutResult(status -> {
            f.jdbc().update(succeed, attempt);
            setSuccessfulAttempt(f.jdbc(), f.obligation(), attempt);
        })).hasStackTraceContaining("payment_success_requires_debit_fk");
        assertThatThrownBy(() -> f.tx().executeWithoutResult(status -> {
            f.jdbc().update(debit, f.obligation(), attempt, "KEY-" + attempt);
            f.jdbc().update(succeed, attempt);
        })).hasStackTraceContaining("payment_success_requires_pointer_fk");
        assertThatThrownBy(() -> f.tx().executeWithoutResult(status ->
                f.jdbc().update(debit, f.obligation(), attempt, "KEY-" + attempt)))
                .hasStackTraceContaining("payment_ledger_obligation_id_attempt_id_source_status_fkey");
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT status FROM payment_attempts", String.class)).isEqualTo("IN_PROGRESS");
        assertThat(f.jdbc().queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class)).isNull();

        var capture = captureInvocation(f.jdbc(), attempt);
        String outcome = f.tx().execute(status ->
                f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt, capture));
        assertThat(outcome).isEqualTo("SUCCEEDED");
        assertThatThrownBy(() -> setSuccessfulAttempt(f.jdbc(), f.obligation(), null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> setSuccessfulAttempt(f.jdbc(), f.obligation(), UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(f.jdbc().queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class))
                .isEqualTo(attempt);

        f.jdbc().update("""
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency)
                VALUES ('REF-1', ?, ?, 'REFUND-KEY', repeat('b', 64), 'canonical-v1', 'ORDER_FAILED', 100, 'VND')
                """, f.obligation(), attempt);
        assertThatThrownBy(() -> f.tx().executeWithoutResult(status -> f.jdbc().update("""
                UPDATE refund_obligations SET status = 'SUCCEEDED', completed_at = clock_timestamp()
                WHERE refund_id = 'REF-1'
                """))).hasStackTraceContaining("refund_success_requires_credit_fk");
        assertThatThrownBy(() -> f.tx().executeWithoutResult(status -> f.jdbc().update("""
                INSERT INTO payment_ledger (account_id, obligation_id, refund_id, direction, amount, currency, operation_key)
                VALUES ('ACCT-1', ?, 'REF-1', 'CREDIT', 100, 'VND', 'REFUND-KEY')
                """, f.obligation()))).hasStackTraceContaining("payment_ledger_obligation_id_refund_id_source_status_fkey");
        assertThat(f.jdbc().queryForObject("SELECT status FROM refund_obligations", String.class)).isEqualTo("IN_PROGRESS");
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
    }

    @Test
    void competingCaptureAttemptsCommitOnlyOneDebit() throws Exception {
        var fixture = effectFixture("effect_capture_race", 200);
        var first = insertAttempt(fixture.jdbc(), fixture.obligation(), 1, false);
        var second = insertAttempt(fixture.jdbc(), fixture.obligation(), 2, false);
        var firstInvocation = captureInvocation(fixture.jdbc(), first);
        var secondInvocation = captureInvocation(fixture.jdbc(), second);
        var competingPid = new CompletableFuture<Integer>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var competitor = fixture.tx().execute(status -> {
                fixture.effects().lockCaptureAttempt("ORDER-1", fixture.obligation(), "OWNER-1", first);
                var pending = executor.submit(() -> assertThatThrownBy(() ->
                        fixture.tx().execute(secondStatus -> {
                            competingPid.complete(fixture.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class));
                            return fixture.effects().postCapture("ORDER-1", fixture.obligation(), "OWNER-1", second,
                                    secondInvocation);
                        })).isInstanceOf(IllegalStateException.class).hasMessage("Obligation already has a successful Attempt"));
                awaitBlockedByCurrentTransaction(fixture.jdbc(), competingPid.orTimeout(10, TimeUnit.SECONDS).join());
                assertThat(fixture.effects().postCapture("ORDER-1", fixture.obligation(), "OWNER-1", first,
                        firstInvocation)).isEqualTo("SUCCEEDED");
                return pending;
            });
            competitor.get(15, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertThat(fixture.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(fixture.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactly("DEBIT");
        assertThat(fixture.jdbc().queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class))
                .isEqualTo(first);
        assertThat(fixture.jdbc().queryForObject("SELECT status FROM payment_attempts WHERE attempt_id = ?",
                String.class, second)).isEqualTo("IN_PROGRESS");
        assertThat(fixture.jdbc().queryForObject("SELECT response_snapshot->>'commandId' FROM operation_journal",
                String.class)).isEqualTo(firstInvocation.commandId().toString());
    }

    @Test
    void captureRollsBackBalanceLedgerResultAndPointerWhenJournalFails() {
        var f = effectFixture("effect_capture_rollback", 100);
        var attempt = insertAttempt(f.jdbc(), f.obligation(), 1, false);
        var invocation = captureInvocation(f.jdbc(), attempt);
        f.jdbc().execute("ALTER TABLE operation_journal ADD CONSTRAINT reject_capture_test CHECK (operation <> 'CAPTURE')");
        assertThatThrownBy(() -> f.tx().execute(status ->
                f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt, invocation)))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("reject_capture_test");
        assertThat(f.jdbc().queryForMap("SELECT balance, version FROM mock_accounts"))
                .containsEntry("balance", new java.math.BigDecimal("100.00")).containsEntry("version", 0L);
        assertThat(f.jdbc().queryForMap("SELECT status, debit_evidence, completed_at FROM payment_attempts"))
                .containsEntry("status", "IN_PROGRESS").containsEntry("debit_evidence", null).containsEntry("completed_at", null);
        assertThat(f.jdbc().queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class)).isNull();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isZero();
        f.jdbc().execute("ALTER TABLE operation_journal DROP CONSTRAINT reject_capture_test");
        String retried = f.tx().execute(status -> f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt,
                invocation));
        assertThat(retried).isEqualTo("SUCCEEDED");
    }

    @Test
    void insufficientBalanceFinalizesWithoutDebitAndRecordsTheResult() {
        var f = effectFixture("effect_capture_no_debit", 50);
        var attempt = insertAttempt(f.jdbc(), f.obligation(), 1, false);
        var invocation = captureInvocation(f.jdbc(), attempt);
        assertThatThrownBy(() -> f.tx().execute(status ->
                f.effects().postCapture("ORDER-1", f.obligation(), "WRONG-OWNER", attempt, invocation)))
                .isInstanceOf(IllegalStateException.class).hasMessage("No account for the verified principal");
        String outcome = f.tx().execute(status -> f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt,
                invocation));
        assertThat(outcome).isEqualTo("FAILED");
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(50);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT response_snapshot->>'debitEvidence' FROM operation_journal",
                String.class)).isEqualTo("NO_DEBIT");
        assertThat(f.jdbc().queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class)).isNull();
    }

    @Test
    void refundJournalFailureRollsBackCreditAndClosureCanLockWithoutAnAccount() {
        var f = effectFixture("effect_refund_rollback", 100);
        var guard = UUID.randomUUID();
        f.tx().executeWithoutResult(status -> f.effects().lockClosureScope("ORDER-GUARD", guard, "OWNER-WITHOUT-ACCOUNT",
                UUID.randomUUID()));
        assertThat(f.jdbc().queryForMap("SELECT status, account_id, amount FROM payment_obligations WHERE obligation_id = ?",
                guard)).containsEntry("status", "GUARD_ONLY").containsEntry("account_id", null).containsEntry("amount", null);

        var attempt = insertAttempt(f.jdbc(), f.obligation(), 1, false);
        var capture = captureInvocation(f.jdbc(), attempt);
        f.tx().execute(status -> f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt, capture));
        String paymentId = f.jdbc().queryForObject("SELECT payment_id FROM payment_attempts WHERE attempt_id = ?",
                String.class, attempt);
        var refund = new PaymentEffectRepository.Invocation(UUID.randomUUID(), UUID.randomUUID(), "TX-REFUND", 1);
        var identity = new CanonicalRefundIdentity("ORDER-1", paymentId, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                refund.intentId(), refund.commandId());
        var wrongPayment = new CanonicalRefundIdentity("ORDER-1", "PAY-OTHER",
                identity.reason(), identity.intentId(), identity.commandId());
        assertThatThrownBy(() -> f.tx().execute(status ->
                f.effects().lockVerifiedRefund(wrongPayment, f.obligation(), "OWNER-1")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("matching successful Capture debit");
        var verified = f.tx().execute(status -> f.effects().lockVerifiedRefund(identity, f.obligation(), "OWNER-1"));
        assertThat(verified.existingRefundId()).isEmpty();
        assertThat(verified.successfulAttemptId()).isEqualTo(attempt);
        assertThat(verified.amount()).isEqualByComparingTo("100.00");
        assertThat(verified.currency()).isEqualTo("VND");
        f.jdbc().update("""
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency, command_id, intent_id)
                VALUES ('REF-1', ?, ?, ?, ?, 'canonical-v1', 'ORDER_FAILED', 100, 'VND', ?, ?)
                """, f.obligation(), attempt, identity.idempotencyKey(), identity.payloadHash(),
                refund.commandId(), refund.intentId());
        var replay = f.tx().execute(status -> f.effects().lockVerifiedRefund(identity, f.obligation(), "OWNER-1"));
        assertThat(replay.existingRefundId()).contains("REF-1");
        var conflict = new CanonicalRefundIdentity("ORDER-1", paymentId, CanonicalRefundIdentity.Reason.ORDER_EXPIRED,
                identity.intentId(), identity.commandId());
        assertThatThrownBy(() -> f.tx().execute(status ->
                f.effects().lockVerifiedRefund(conflict, f.obligation(), "OWNER-1")))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });
        for (var mismatch : List.of(
                new PaymentEffectRepository.Invocation(UUID.randomUUID(), refund.intentId(), "TX-WRONG-COMMAND", 1),
                new PaymentEffectRepository.Invocation(refund.commandId(), UUID.randomUUID(), "TX-WRONG-INTENT", 1))) {
            assertThatThrownBy(() -> f.tx().executeWithoutResult(status ->
                    f.effects().lockRefund("ORDER-1", f.obligation(), "OWNER-1", "REF-1", mismatch)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Refund invocation does not match");
            assertThatThrownBy(() -> f.tx().executeWithoutResult(status ->
                    f.effects().postRefund("ORDER-1", f.obligation(), "OWNER-1", "REF-1", mismatch)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Refund invocation does not match");
        }
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT status FROM refund_obligations", String.class)).isEqualTo("IN_PROGRESS");
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        assertThat(f.jdbc().queryForList("SELECT operation FROM operation_journal", String.class)).containsExactly("CAPTURE");
        assertThatThrownBy(() -> f.jdbc().update("UPDATE refund_obligations SET command_id = ?", UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("append-only");
        f.jdbc().execute("ALTER TABLE operation_journal ADD CONSTRAINT reject_refund_test CHECK (operation <> 'REFUND')");
        assertThatThrownBy(() -> f.tx().executeWithoutResult(status ->
                f.effects().postRefund("ORDER-1", f.obligation(), "OWNER-1", "REF-1", refund)))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("reject_refund_test");
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT status FROM refund_obligations", String.class)).isEqualTo("IN_PROGRESS");
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        assertThat(f.jdbc().queryForList("SELECT operation FROM operation_journal", String.class)).containsExactly("CAPTURE");
        f.jdbc().execute("ALTER TABLE operation_journal DROP CONSTRAINT reject_refund_test");
        var retry = new PaymentEffectRepository.Invocation(refund.commandId(), refund.intentId(), "TX-REFUND-RETRY", 2);
        f.tx().executeWithoutResult(status -> {
            f.effects().lockRefund("ORDER-1", f.obligation(), "OWNER-1", "REF-1", retry);
            f.effects().postRefund("ORDER-1", f.obligation(), "OWNER-1", "REF-1", retry);
        });
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");
        var refundQuery = new RefundQueryRepository(f.jdbc());
        var succeeded = refundQuery.findByRefundId("REF-1");
        assertThat(succeeded.status()).isEqualTo("SUCCEEDED");
        assertThat(succeeded.refundedAt()).isNotNull();
        assertThat(refundQuery.findByKey(succeeded.idempotencyKey())).isEqualTo(succeeded);
        assertThat(f.jdbc().queryForMap("""
                SELECT command_id, intent_id, target_transaction_id FROM operation_journal WHERE operation = 'REFUND'
                """)).containsEntry("command_id", refund.commandId()).containsEntry("intent_id", refund.intentId())
                .containsEntry("target_transaction_id", retry.targetTransactionId());
    }

    @Test
    void refundDomainRollsBackNewRefundAndReplaysAfterSuccessfulRetry() {
        var f = effectFixture("refund_domain_transaction", 100);
        var identity = captureForRefund(f);
        var refunds = new RefundQueryRepository(f.jdbc());
        var service = new CanonicalRefundService(f.effects(), refunds);
        var failedInvocation = new PaymentEffectRepository.Invocation(identity.commandId(), identity.intentId(),
                "REFUND-FAIL", 1);
        var failedGrant = new CanonicalRefundService.VerifiedRefund(f.obligation(), "OWNER-1",
                identity.payloadHash(), failedInvocation);

        f.jdbc().execute("ALTER TABLE operation_journal ADD CONSTRAINT reject_refund_domain CHECK (operation <> 'REFUND')");
        assertThatThrownBy(() -> f.tx().execute(status -> service.refund(identity, failedGrant)))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("reject_refund_domain");
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM refund_obligations", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isZero();
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        assertThat(f.jdbc().queryForList("SELECT operation FROM operation_journal", String.class)).containsExactly("CAPTURE");

        f.jdbc().execute("ALTER TABLE operation_journal DROP CONSTRAINT reject_refund_domain");
        var retryInvocation = new PaymentEffectRepository.Invocation(identity.commandId(), identity.intentId(),
                "REFUND-RETRY", 2);
        var retryGrant = new CanonicalRefundService.VerifiedRefund(f.obligation(), "OWNER-1",
                identity.payloadHash(), retryInvocation);
        var succeeded = f.tx().execute(status -> service.refund(identity, retryGrant));
        assertThat(succeeded.status()).isEqualTo("SUCCEEDED");
        assertThat(succeeded.amount()).isEqualTo("100.00");
        assertThat(succeeded.refundedAt()).isNotNull();
        var committed = refundState(f.jdbc());
        for (int replayNumber = 1; replayNumber <= 10; replayNumber++) {
            var grant = refundGrant(f, identity, "REFUND-REPLAY-" + replayNumber, 2 + replayNumber);
            var replay = f.tx().execute(status -> service.refund(identity, grant));
            assertThat(replay).as("Refund replay %d", replayNumber).isEqualTo(succeeded);
            assertThat(refundState(f.jdbc())).as("Database after replay %d", replayNumber).isEqualTo(committed);
        }

        for (var conflicting : List.of(
                new CanonicalRefundIdentity(identity.orderId(), identity.paymentId(),
                        CanonicalRefundIdentity.Reason.ORDER_EXPIRED, identity.intentId(), identity.commandId()),
                new CanonicalRefundIdentity(identity.orderId(), identity.paymentId(), identity.reason(),
                        UUID.randomUUID(), identity.commandId()),
                new CanonicalRefundIdentity(identity.orderId(), identity.paymentId(), identity.reason(),
                        identity.intentId(), UUID.randomUUID()))) {
            assertThat(conflicting.idempotencyKey()).isEqualTo(identity.idempotencyKey());
            assertThatThrownBy(() -> f.tx().execute(status ->
                    service.refund(conflicting, refundGrant(f, conflicting, "REFUND-CONFLICT", 13))))
                    .isInstanceOfSatisfying(PaymentException.class, error -> {
                        assertThat(error.status()).isEqualTo(409);
                        assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                    });
            assertThat(refundState(f.jdbc())).isEqualTo(committed);
        }
        assertThat(refunds.findByRefundId(succeeded.refundId())).isEqualTo(succeeded);
        assertThat(refunds.findByKey(identity.idempotencyKey())).isEqualTo(succeeded);
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(f.jdbc().queryForList("SELECT operation FROM operation_journal", String.class))
                .containsExactlyInAnyOrder("CAPTURE", "REFUND");
    }

    private static List<List<String>> refundState(JdbcTemplate jdbc) {
        return List.of("mock_accounts", "payment_obligations", "payment_attempts",
                "refund_obligations", "payment_ledger", "operation_journal").stream()
                .map(table -> jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY 1",
                        String.class)).toList();
    }

    @Test
    void concurrentRefundTransactionsReturnTheSameSnapshotAndPostOneCredit() throws Exception {
        var f = effectFixture("refund_domain_race", 100);
        var identity = captureForRefund(f);
        var refunds = new RefundQueryRepository(f.jdbc());
        var service = new CanonicalRefundService(f.effects(), refunds);
        var first = refundGrant(f, identity, "REFUND-FIRST", 1);
        var duplicate = refundGrant(f, identity, "REFUND-DUPLICATE", 2);
        var wrongOwner = new CanonicalRefundService.VerifiedRefund(f.obligation(), "OTHER-OWNER",
                identity.payloadHash(), first.invocation());
        f.jdbc().update("INSERT INTO mock_accounts VALUES ('OTHER-ACCT', 'OTHER-OWNER', 'VND', 100, 0)");
        assertThatThrownBy(() -> f.tx().execute(status -> service.refund(identity, wrongOwner)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not match the verified account");
        var competingPid = new CompletableFuture<Integer>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = f.tx().execute(status -> {
                var snapshot = service.refund(identity, first);
                var competing = executor.submit(() -> f.tx().execute(next -> {
                    competingPid.complete(f.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return service.refund(identity, duplicate);
                }));
                awaitBlockedByCurrentTransaction(f.jdbc(), competingPid.orTimeout(10, TimeUnit.SECONDS).join());
                return Map.entry(snapshot, competing);
            });
            assertThat(result.getValue().get(15, TimeUnit.SECONDS)).isEqualTo(result.getKey());
            assertThat(refunds.findByKey(identity.idempotencyKey())).isEqualTo(result.getKey());
        } finally {
            executor.shutdownNow();
        }
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM refund_obligations", Integer.class)).isOne();
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts WHERE principal_id = 'OWNER-1'",
                Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger WHERE direction = 'CREDIT'",
                Integer.class)).isOne();
        assertThat(f.jdbc().queryForList("""
                SELECT target_transaction_id FROM operation_journal WHERE operation = 'REFUND'
                """, String.class)).containsExactly("REFUND-FIRST");
    }

    @Test
    void refundRejectsMissingUnknownAndFailedCaptureWithoutWriting() {
        var f = effectFixture("refund_unverified_capture", 50);
        var service = new CanonicalRefundService(f.effects(), new RefundQueryRepository(f.jdbc()));
        var missing = new CanonicalRefundIdentity("ORDER-1", "PAY-MISSING", CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> f.tx().execute(status ->
                service.refund(missing, refundGrant(f, missing, "REFUND-MISSING", 1))))
                .isInstanceOf(IllegalStateException.class);

        UUID attempt = insertAttempt(f.jdbc(), f.obligation(), 1, false);
        String paymentId = f.jdbc().queryForObject("SELECT payment_id FROM payment_attempts WHERE attempt_id = ?",
                String.class, attempt);
        var identity = new CanonicalRefundIdentity("ORDER-1", paymentId, missing.reason(),
                missing.intentId(), missing.commandId());
        f.jdbc().update("UPDATE payment_attempts SET status = 'UNKNOWN' WHERE attempt_id = ?", attempt);
        assertThatThrownBy(() -> f.tx().execute(status ->
                service.refund(identity, refundGrant(f, identity, "REFUND-UNKNOWN", 1))))
                .isInstanceOf(IllegalStateException.class);

        f.jdbc().update("UPDATE payment_attempts SET status = 'IN_PROGRESS' WHERE attempt_id = ?", attempt);
        var capture = captureInvocation(f.jdbc(), attempt);
        var captureResult = f.tx().execute(status ->
                f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt, capture));
        assertThat(captureResult).isEqualTo("FAILED");
        assertThatThrownBy(() -> f.tx().execute(status ->
                service.refund(identity, refundGrant(f, identity, "REFUND-FAILED-CAPTURE", 1))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM refund_obligations", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(50);
        assertThat(f.jdbc().queryForList("SELECT operation FROM operation_journal", String.class)).containsExactly("CAPTURE");
    }

    @Test
    void refundRejectsInProgressCaptureWithoutChangingPaymentState() {
        var f = effectFixture("refund_in_progress_capture", 100);
        UUID attempt = insertAttempt(f.jdbc(), f.obligation(), 1, false);
        var paymentId = f.jdbc().queryForObject("""
                SELECT payment_id FROM payment_attempts
                WHERE attempt_id = ? AND status = 'IN_PROGRESS' AND debit_evidence IS NULL
                """, String.class, attempt);
        var identity = new CanonicalRefundIdentity("ORDER-1", paymentId,
                CanonicalRefundIdentity.Reason.ORDER_FAILED, UUID.randomUUID(), UUID.randomUUID());
        var grant = refundGrant(f, identity, "REFUND-IN-PROGRESS-CAPTURE", 1);
        var service = new CanonicalRefundService(f.effects(), new RefundQueryRepository(f.jdbc()));
        var before = refundState(f.jdbc());

        assertThatThrownBy(() -> f.tx().execute(status -> service.refund(identity, grant)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Attempt does not match the verified obligation");
        assertThat(refundState(f.jdbc())).isEqualTo(before);
    }

    @Test
    void refundRejectsCaptureBoundToAnotherOrderBeforeWritingCredit() {
        var f = effectFixture("refund_wrong_order_binding", 100);
        var verified = captureForRefund(f);
        var wrongOrder = new CanonicalRefundIdentity("ORDER-OTHER", verified.paymentId(), verified.reason(),
                verified.intentId(), verified.commandId());
        var before = refundState(f.jdbc());

        assertThatThrownBy(() -> f.tx().execute(status ->
                new CanonicalRefundService(f.effects(), new RefundQueryRepository(f.jdbc()))
                        .refund(wrongOrder, refundGrant(f, wrongOrder, "REFUND-WRONG-ORDER", 1))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Active obligation does not match the verified account");
        assertThat(refundState(f.jdbc())).isEqualTo(before);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM refund_obligations", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger WHERE direction = 'CREDIT'",
                Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isZero();
    }

    @Test
    void finalFailedRefundIsReadOnlyAndCannotPostCreditOnReplay() {
        var f = effectFixture("refund_final_failed", 100);
        var identity = captureForRefund(f);
        var refunds = new RefundQueryRepository(f.jdbc());
        var service = new CanonicalRefundService(f.effects(), refunds);
        assertThatThrownBy(() -> refunds.findByRefundId("MISSING"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(404));
        assertThatThrownBy(() -> refunds.findByKey(identity.idempotencyKey()))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("REFUND_NOT_FOUND"));
        assertThatThrownBy(() -> refunds.findByRefundId("invalid/id"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("INVALID_IDENTIFIER"));
        assertThatThrownBy(() -> refunds.findByKey("invalid key"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("INVALID_IDEMPOTENCY_KEY"));
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM refund_obligations", Integer.class)).isZero();

        f.jdbc().update("""
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency, command_id, intent_id,
                    status, completed_at, manual_intervention, reason_code)
                SELECT 'REF-FAILED', obligation_id, successful_attempt_id, ?, ?, 'canonical-v1',
                    'ORDER_FAILED', amount, currency, ?, ?, 'FAILED', statement_timestamp(), TRUE, 'VERIFIED_FAILURE'
                FROM payment_obligations WHERE obligation_id = ?
                """, identity.idempotencyKey(), identity.payloadHash(), identity.commandId(), identity.intentId(),
                f.obligation());
        var before = f.jdbc().queryForObject("SELECT to_jsonb(r)::text FROM refund_obligations r", String.class);
        var snapshot = refunds.findByRefundId("REF-FAILED");
        assertThat(snapshot.status()).isEqualTo("FAILED");
        assertThat(snapshot.refundedAt()).isNull();
        assertThat(refunds.findByKey(identity.idempotencyKey())).isEqualTo(snapshot);
        var replay = f.tx().execute(status -> service.refund(identity, refundGrant(f, identity, "FAILED-REPLAY", 2)));
        assertThat(replay).isEqualTo(snapshot);
        assertThat(f.jdbc().queryForObject("SELECT to_jsonb(r)::text FROM refund_obligations r", String.class))
                .isEqualTo(before);
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isZero();
        assertThat(f.jdbc().queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        assertThat(f.jdbc().queryForList("SELECT operation FROM operation_journal", String.class)).containsExactly("CAPTURE");
    }

    private static CanonicalRefundIdentity captureForRefund(EffectFixture fixture) {
        UUID attempt = insertAttempt(fixture.jdbc(), fixture.obligation(), 1, false);
        var capture = captureInvocation(fixture.jdbc(), attempt);
        fixture.tx().execute(status ->
                fixture.effects().postCapture("ORDER-1", fixture.obligation(), "OWNER-1", attempt, capture));
        String paymentId = fixture.jdbc().queryForObject("SELECT payment_id FROM payment_attempts WHERE attempt_id = ?",
                String.class, attempt);
        return new CanonicalRefundIdentity("ORDER-1", paymentId, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());
    }

    private static CanonicalRefundService.VerifiedRefund refundGrant(EffectFixture fixture,
            CanonicalRefundIdentity identity, String transactionId, long generation) {
        var invocation = new PaymentEffectRepository.Invocation(identity.commandId(), identity.intentId(),
                transactionId, generation);
        return new CanonicalRefundService.VerifiedRefund(fixture.obligation(), "OWNER-1", identity.payloadHash(), invocation);
    }

    @Test
    void proofHistoryUpgradePreservesV007CaptureJournalWithoutBackfill() {
        String schema = "capture_proof_upgrade";
        var old = effectFixture(schema, 200);
        UUID attempt = insertAttempt(old.jdbc(), old.obligation(), 1, false);
        var invocation = captureInvocation(old.jdbc(), attempt);
        String outcome = old.tx().execute(status ->
                old.effects().postCapture("ORDER-1", old.obligation(), "OWNER-1", attempt, invocation));
        assertThat(outcome).isEqualTo("SUCCEEDED");
        String journalSql = "SELECT to_jsonb(j)::text FROM operation_journal j";
        var before = old.jdbc().queryForObject(journalSql, String.class);
        var migrations = old.jdbc().queryForList(
                "SELECT version, checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");

        var upgraded = new JdbcTemplate(migratedDatabase(schema, "8"));
        assertThat(upgraded.queryForObject(journalSql, String.class)).isEqualTo(before);
        assertThat(upgraded.queryForList("""
                SELECT version, checksum FROM flyway_schema_history
                WHERE version IS NOT NULL AND version <> '008' ORDER BY installed_rank
                """)).isEqualTo(migrations);
        assertThat(upgraded.queryForObject("SELECT count(*) FROM payment_journal_proof_history", Integer.class))
                .isZero();
        for (String change : List.of("UPDATE payment_journal_proof_history SET resource_version = 2",
                "DELETE FROM payment_journal_proof_history", "TRUNCATE payment_journal_proof_history")) {
            assertThatThrownBy(() -> upgraded.execute(change)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
    }

    @Test
    void upgradedUnboundRefundIsPreservedAndCannotPostCredit() {
        String schema = "refund_binding_upgrade";
        var oldDatabase = migratedDatabase(schema, "6");
        var oldJdbc = new JdbcTemplate(oldDatabase);
        var oldTx = new TransactionTemplate(new DataSourceTransactionManager(oldDatabase));
        var mode = new PaymentWriteModeRepository(oldJdbc);
        oldTx.executeWithoutResult(status -> mode.cutOverToCanonical());
        oldJdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 100, 0)");
        UUID obligation = UUID.randomUUID();
        insertObligation(oldJdbc, obligation, "ORDER-1", "OWNER-1");
        UUID attempt = insertAttempt(oldJdbc, obligation, 1, false);
        var capture = captureInvocation(oldJdbc, attempt);
        var oldEffects = new PaymentEffectRepository(oldJdbc, mode);
        oldTx.execute(status -> oldEffects.postCapture("ORDER-1", obligation, "OWNER-1", attempt, capture));
        oldJdbc.update("""
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency)
                VALUES ('REF-1', ?, ?, 'REFUND-KEY', repeat('b', 64), 'canonical-v1', 'ORDER_FAILED', 100, 'VND')
                """, obligation, attempt);
        var before = oldJdbc.queryForObject("SELECT to_jsonb(r)::text FROM refund_obligations r", String.class);

        var database = migratedDatabase(schema, "7");
        var jdbc = new JdbcTemplate(database);
        var refundQuery = new RefundQueryRepository(jdbc);
        var pending = refundQuery.findByRefundId("REF-1");
        assertThat(refundQuery.findByKey("REFUND-KEY")).isEqualTo(pending);
        assertThat(pending.orderId()).isEqualTo("ORDER-1");
        assertThat(pending.paymentId()).isEqualTo(jdbc.queryForObject("SELECT payment_id FROM payment_attempts", String.class));
        assertThat(pending.amount()).isEqualTo("100.00");
        assertThat(pending.currency()).isEqualTo("VND");
        assertThat(pending.reason()).isEqualTo("ORDER_FAILED");
        assertThat(pending.createdAt()).isNotNull();
        assertThat(pending.status()).isEqualTo("IN_PROGRESS");
        assertThat(pending.refundedAt()).isNull();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var effects = new PaymentEffectRepository(jdbc, new PaymentWriteModeRepository(jdbc));
        var invocation = new PaymentEffectRepository.Invocation(UUID.randomUUID(), UUID.randomUUID(), "TX-UNBOUND", 1);
        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                effects.postRefund("ORDER-1", obligation, "OWNER-1", "REF-1", invocation)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Refund invocation does not match");
        assertThat(jdbc.queryForObject("""
                SELECT (to_jsonb(r) - 'command_id' - 'intent_id')::text FROM refund_obligations r
                WHERE command_id IS NULL AND intent_id IS NULL
                """, String.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        assertThat(jdbc.queryForList("SELECT operation FROM operation_journal", String.class)).containsExactly("CAPTURE");
    }

    @Test
    void independentlyAuthorizedRetryDebitsOnceAndKeepsFailedAttemptReplay() {
        var f = effectFixture("canonical_capture_business_retry", 50);
        var service = new CanonicalCaptureService(f.effects(),
                new CanonicalCaptureReplayRepository(f.jdbc(), new ObjectMapper()), mock(PaymentOrderGateClient.class));

        var first = retryCommand(f.obligation(), "a");
        var failed = f.tx().execute(status -> service.capture(first, captureGrant(first, "TX-FAILED", 1)));
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("debitEvidence").asText()).isEqualTo("NO_DEBIT");
        assertThat(failed.path("retryable").asBoolean()).isTrue();
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(50);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();

        // Set up sufficient funds in the fixture before an independently authorized business retry.
        f.jdbc().update("UPDATE mock_accounts SET balance = 150 WHERE account_id = 'ACCT-1'");
        var second = retryCommand(f.obligation(), "b");
        assertThatThrownBy(() -> f.tx().execute(status ->
                service.capture(second, captureGrant(first, "TX-WRONG-GRANT", 1))))
                .isInstanceOf(PaymentException.class).hasMessageContaining("verified Order grant");
        var succeeded = f.tx().execute(status -> service.capture(second, captureGrant(second, "TX-SUCCESS", 2)));
        assertThat(succeeded.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(succeeded.path("debitEvidence").asText()).isEqualTo("POSTED");

        var third = retryCommand(f.obligation(), "c");
        assertThatThrownBy(() -> f.tx().execute(status ->
                service.capture(third, captureGrant(third, "TX-BLOCKED", 3))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("successful Attempt");
        var replay = f.tx().execute(status -> service.capture(first, captureGrant(first, "TX-REPLAY", 1)));
        assertThat(replay).isEqualTo(failed);
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(50);
        assertThat(f.jdbc().queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class))
                .isEqualTo(second.attemptId());
        assertThat(f.jdbc().queryForList("SELECT attempt_id FROM payment_ledger WHERE direction = 'DEBIT'", UUID.class))
                .containsExactly(second.attemptId());
        assertThat(f.jdbc().queryForList("SELECT attempt_id FROM payment_attempts ORDER BY ordinal", UUID.class))
                .containsExactly(first.attemptId(), second.attemptId());
        assertThat(f.jdbc().queryForList("SELECT target_transaction_id FROM operation_journal", String.class))
                .containsExactlyInAnyOrder("TX-FAILED", "TX-SUCCESS");
    }

    private static CanonicalCaptureCommand retryCommand(UUID obligation, String hashCharacter) {
        UUID attempt = UUID.randomUUID();
        return new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, hashCharacter.repeat(64), "ORDER-1", obligation, attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
    }

    @Test
    void canonicalDuplicateCommandsSerializeAndReturnOneDebitSnapshot() throws Exception {
        var f = effectFixture("canonical_same_command_race", 200);
        var service = new CanonicalCaptureService(f.effects(),
                new CanonicalCaptureReplayRepository(f.jdbc(), new ObjectMapper()), mock(PaymentOrderGateClient.class));
        UUID attempt = UUID.randomUUID();
        var command = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", f.obligation(), attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + f.obligation() + ":" + attempt + ":v1");
        var firstGrant = captureGrant(command, "TX-FIRST", 1);
        var duplicateGrant = captureGrant(command, "TX-DUPLICATE", 1);
        var competingPid = new CompletableFuture<Integer>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var firstResult = f.tx().execute(status -> {
                var snapshot = service.capture(command, firstGrant);
                var duplicate = executor.submit(() -> f.tx().execute(next -> {
                    competingPid.complete(f.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return service.capture(command, duplicateGrant);
                }));
                awaitBlockedByCurrentTransaction(f.jdbc(), competingPid.orTimeout(10, TimeUnit.SECONDS).join());
                return Map.entry(snapshot, duplicate);
            });
            assertThat(firstResult.getValue().get(15, TimeUnit.SECONDS)).isEqualTo(firstResult.getKey());
        } finally {
            executor.shutdownNow();
        }
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isOne();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isOne();
        assertThat(f.jdbc().queryForList("SELECT target_transaction_id FROM operation_journal", String.class))
                .containsExactly("TX-FIRST");
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-attempt", "different-attempt", "newer-generation"})
    void capturePreparationAppliesTheTombstoneOnlyToItsAttemptCommandAndGeneration(String scenario) {
        var f = effectFixture("capture_fence_" + scenario.replace('-', '_'), 100);
        UUID closedAttempt = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        f.jdbc().update("""
                INSERT INTO closure_journal (closure_id, idempotency_key, obligation_id, operation,
                    attempt_id, command_id, request_hash, status, closed_at)
                VALUES ('CLOSE-FENCE', 'closure-fence-key', ?, 'CAPTURE', ?, ?, repeat('c', 64),
                    'NO_EFFECT', clock_timestamp())
                """, f.obligation(), closedAttempt, commandId);
        f.jdbc().update("""
                INSERT INTO closure_tombstones (closure_id, obligation_id, operation, attempt_id,
                    command_id, request_hash, closed_generation, no_effect_at)
                VALUES ('CLOSE-FENCE', ?, 'CAPTURE', ?, ?, repeat('c', 64), 3, clock_timestamp())
                """, f.obligation(), closedAttempt, commandId);
        UUID attempt = scenario.equals("different-attempt") ? UUID.randomUUID() : closedAttempt;
        long generation = scenario.equals("newer-generation") ? 4 : 3;
        var command = new CanonicalCaptureCommand(commandId, "trace", UUID.randomUUID(), UUID.randomUUID(),
                generation, "a".repeat(64), "ORDER-1", f.obligation(), attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + f.obligation() + ":" + attempt + ":v1");
        var grant = captureGrant(command, "TX-FENCE", 1);
        if (scenario.equals("same-attempt")) {
            assertThatThrownBy(() -> f.tx().execute(status -> f.effects().prepareCapture(command,
                    grant.principalId(), grant.payloadHash(), grant.ordinal(), grant.invocation())))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed for this generation");
            assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isZero();
        } else {
            // A fixture grant isolates the Payment fence. This does not imply Order would grant it.
            f.tx().execute(status -> f.effects().prepareCapture(command, grant.principalId(), grant.payloadHash(),
                    grant.ordinal(), grant.invocation()));
            assertThat(f.jdbc().queryForObject("SELECT attempt_id FROM payment_attempts", UUID.class)).isEqualTo(attempt);
        }
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isZero();
    }

    private static CanonicalCaptureService.VerifiedCapture captureGrant(CanonicalCaptureCommand command,
            String targetTransactionId, int ordinal) {
        return new CanonicalCaptureService.VerifiedCapture(command.ownerPrincipalId(), command.payloadHash(), ordinal,
                new PaymentEffectRepository.Invocation(command.commandId(), command.intentId(),
                        targetTransactionId, command.generation()));
    }

    @Test
    void canonicalCaptureRollsBackPreparationAndDebitOnJournalFailureAndReplaysAfterRetry() {
        var database = migratedDatabase("canonical_capture_transaction", "7");
        var jdbc = new JdbcTemplate(database);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(jdbc);
        tx.executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 100, 0)");
        var service = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode),
                new CanonicalCaptureReplayRepository(jdbc, new ObjectMapper()), mock(PaymentOrderGateClient.class));
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        var command = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt, "OWNER-1", "75.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
        var invocation = new PaymentEffectRepository.Invocation(command.commandId(), command.intentId(), "TX-1", 1);
        var grant = new CanonicalCaptureService.VerifiedCapture("OWNER-1", command.payloadHash(), 1, invocation);
        jdbc.execute("ALTER TABLE operation_journal ADD CONSTRAINT reject_capture_fixture CHECK (operation <> 'CAPTURE')");
        assertThatThrownBy(() -> tx.execute(status -> service.capture(command, grant)))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("reject_capture_fixture");
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        for (String table : List.of("payment_obligations", "payment_attempts", "payment_ledger", "operation_journal")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
        jdbc.execute("ALTER TABLE operation_journal DROP CONSTRAINT reject_capture_fixture");
        var retry = new CanonicalCaptureService.VerifiedCapture("OWNER-1", command.payloadHash(), 1,
                new PaymentEffectRepository.Invocation(command.commandId(), command.intentId(), "TX-2", 1));
        var saved = tx.execute(status -> service.capture(command, retry));
        assertThat(saved.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(saved.path("debitEvidence").asText()).isEqualTo("POSTED");
        assertThat(saved.size()).isEqualTo(14);
        var replay = tx.execute(status -> service.capture(command, retry));
        assertThat(replay).isEqualTo(saved);
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(25);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT target_transaction_id FROM operation_journal", String.class))
                .isEqualTo("TX-2");
    }

    @ParameterizedTest
    @ValueSource(ints = {175, 50})
    void forwardCaptureRollsBackBeforeCommitAndRecoversAfterResponseLoss(int balance) throws Exception {
        var db = migratedDatabase("capture_forward_transaction_" + balance, "10");
        var jdbc = new JdbcTemplate(db);
        var manager = new DataSourceTransactionManager(db);
        var mode = new PaymentWriteModeRepository(jdbc);
        new TransactionTemplate(manager).executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', ?, 0)", balance);
        var accountBefore = jdbc.queryForMap("SELECT * FROM mock_accounts");
        var effectTables = List.of("payment_obligations", "payment_attempts", "payment_ledger",
                "operation_journal", "payment_journal_proof_history");

        var command = retryCommand(UUID.randomUUID(), "a");
        var grant = new CanonicalCaptureService.VerifiedAttempt("OWNER-1", command.payloadHash(), 1);
        var gate = mock(PaymentOrderGateClient.class);
        var invocations = new ArrayList<UUID>();
        var targets = new ArrayList<UUID>();
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.hasResource(db)).isTrue();
            assertThat(jdbc.queryForObject("""
                    SELECT status = 'GUARD_ONLY' AND account_id IS NULL AND amount IS NULL AND currency IS NULL
                    FROM payment_obligations WHERE obligation_id = ?
                    """, Boolean.class, command.obligationId())).isTrue();
            assertThat(jdbc.queryForMap("SELECT * FROM mock_accounts")).isEqualTo(accountBefore);
            for (String table : List.of("payment_attempts", "payment_ledger", "operation_journal")) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
            }
            invocations.add(call.getArgument(1));
            targets.add(call.getArgument(2));
            if (invocations.size() == 1) throw new PaymentException(409, "GATE_DENIED", "Denied by fixture");
            if (invocations.size() == 2) throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Lost fixture response");
            if (invocations.size() == 4) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        throw new IllegalStateException("Fixture lost Capture response after durable commit");
                    }
                });
            }
            return null;
        }).when(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));

        var journal = new CanonicalCaptureReplayRepository(jdbc, new ObjectMapper());
        var service = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode), journal, gate);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(interceptor);
        var forward = (CanonicalCaptureService) proxy.getProxy();

        var wrongGrant = new CanonicalCaptureService.VerifiedAttempt("OTHER", command.payloadHash(), 1);
        assertThatThrownBy(() -> forward.captureWithGate(command, wrongGrant))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
        assertThat(invocations).isEmpty();
        for (String error : List.of("GATE_DENIED", "SERVICE_UNAVAILABLE")) {
            assertThatThrownBy(() -> forward.captureWithGate(command, grant))
                    .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo(error));
            for (String table : effectTables) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
            }
            assertThat(jdbc.queryForMap("SELECT * FROM mock_accounts")).isEqualTo(accountBefore);
        }

        jdbc.execute("ALTER TABLE payment_journal_proof_history ADD CONSTRAINT reject_test_proof CHECK (false)");
        try {
            assertThatThrownBy(() -> forward.captureWithGate(command, grant))
                    .hasRootCauseInstanceOf(java.sql.SQLException.class)
                    .rootCause().satisfies(error ->
                            assertThat(((java.sql.SQLException) error).getSQLState()).isEqualTo("23514"));
            for (String table : effectTables) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
            }
            assertThat(jdbc.queryForMap("SELECT * FROM mock_accounts")).isEqualTo(accountBefore);
        } finally {
            jdbc.execute("ALTER TABLE payment_journal_proof_history DROP CONSTRAINT reject_test_proof");
        }

        boolean funded = balance >= 100;
        assertThatThrownBy(() -> forward.captureWithGate(command, grant))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Fixture lost Capture response after durable commit");
        var committed = journal.replay(command, "OWNER-1").orElseThrow();
        assertThat(committed.path("status").asText()).isEqualTo(funded ? "SUCCEEDED" : "FAILED");
        String proofSql = "SELECT to_jsonb(p)::text FROM payment_journal_proof_history p";
        var proof = jdbc.queryForObject(proofSql, String.class);
        assertThat(forward.captureWithGate(command, grant)).isEqualTo(committed);
        assertThat(jdbc.queryForObject(proofSql, String.class)).isEqualTo(proof);
        assertThat(jdbc.queryForMap("""
                SELECT attempt_id, command_id, intent_id, result->>'paymentId' AS payment_id,
                       result->>'debitEvidence' AS debit_evidence, (result->>'retryable')::boolean AS retryable
                FROM payment_journal_proof_history
                """)).containsEntry("attempt_id", command.attemptId())
                .containsEntry("command_id", command.commandId()).containsEntry("intent_id", command.intentId())
                .containsEntry("payment_id", committed.path("paymentId").asText())
                .containsEntry("debit_evidence", funded ? "POSTED" : "NO_DEBIT")
                .containsEntry("retryable", !funded);
        assertThat(invocations).hasSize(4).doesNotHaveDuplicates();
        assertThat(targets).hasSize(4).doesNotHaveDuplicates();
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class))
                .isEqualTo(funded ? balance - 100 : balance);
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_ledger", UUID.class))
                .isEqualTo(funded ? List.of(command.attemptId()) : List.of());
        assertThat(jdbc.queryForList("SELECT target_transaction_id FROM operation_journal", String.class))
                .containsExactly(targets.get(3).toString());

        var json = new ObjectMapper();
        var mvc = MockMvcBuilders.standaloneSetup(new com.example.orderworkflow.payment.api.PaymentJournalProofController(
                        new PaymentEffectRepository(jdbc, mode)))
                .setControllerAdvice(new PaymentErrorHandler())
                .addInterceptors(application.getBean("paymentOrderAuthentication", HandlerInterceptor.class))
                .build();
        String lookup = "/internal/v1/journal-proofs/" + command.intentId() + "/versions/";
        String query = "?operation=CAPTURE&commandId=" + command.commandId();
        String path = lookup + "1" + query;
        var credentials = orderHeaders("trace");
        assertThat(http.exchange(path, HttpMethod.HEAD, HttpEntity.EMPTY, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("Authorization", "Bearer " + "x".repeat(43)).header("X-Correlation-Id", "trace"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("Authorization", credentials.getFirst("Authorization")))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path + "&commandId=" + command.commandId()).headers(credentials))
                .andExpect(status().isBadRequest());
        mvc.perform(get(lookup + "-1" + query).headers(credentials)).andExpect(status().isBadRequest());
        mvc.perform(get(lookup + "2" + query).headers(credentials)).andExpect(status().isNotFound());
        mvc.perform(get(lookup + "1?operation=REFUND&commandId=" + command.commandId()).headers(credentials))
                .andExpect(status().isNotFound());
        mvc.perform(get(lookup + "1?operation=CAPTURE&commandId=" + UUID.randomUUID()).headers(credentials))
                .andExpect(status().isNotFound());
        var historical = json.readTree(mvc.perform(get(path).headers(credentials)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        assertThat(historical.size()).isEqualTo(20);
        assertThat(historical.path("amount").asText()).isEqualTo(committed.path("amount").asText());
        assertThat(historical.path("resourceVersion").isIntegralNumber()).isTrue();
        assertThat(historical.path("closure").isNull()).isTrue();
        assertThat(historical.path("tombstone").isNull()).isTrue();
        assertThat(historical.path("commandKey").asText()).isEqualTo(command.idempotencyKey());
        assertThat(historical.path("result").path("debitEvidence")).isEqualTo(committed.path("debitEvidence"));
        var preimage = new TreeMap<String, com.fasterxml.jackson.databind.JsonNode>();
        historical.fields().forEachRemaining(field -> preimage.put(field.getKey(), field.getValue()));
        List.of("result", "commandKey", "closure", "tombstone", "evidenceHash").forEach(preimage::remove);
        assertThat(preimage).hasSize(15);
        assertThat(historical.path("evidenceHash").asText()).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(preimage))));

        if (!funded) {
            jdbc.update("UPDATE mock_accounts SET balance = 150 WHERE account_id = 'ACCT-1'");
            var next = retryCommand(command.obligationId(), "b");
            var nextGrant = new CanonicalCaptureService.VerifiedAttempt("OWNER-1", next.payloadHash(), 2);
            assertThat(forward.captureWithGate(next, nextGrant).path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(json.readTree(mvc.perform(get(path).headers(credentials)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray())).isEqualTo(historical);
        }
    }

    @Test
    void concurrentForwardCapturePublishesOneProofOnlyAfterCommit() throws Exception {
        var dataSource = migratedDatabase("capture_proof_concurrency", "10");
        var db = new JdbcTemplate(dataSource);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var mode = new PaymentWriteModeRepository(db);
        tx.executeWithoutResult(status -> mode.cutOverToCanonical());
        db.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 175, 0)");
        var command = retryCommand(UUID.randomUUID(), "a");
        var grant = new CanonicalCaptureService.VerifiedAttempt("OWNER-1", command.payloadHash(), 1);
        var gate = mock(PaymentOrderGateClient.class);
        var forward = new CanonicalCaptureService(new PaymentEffectRepository(db, mode),
                new CanonicalCaptureReplayRepository(db, new ObjectMapper()), gate);
        var competitorPid = new CompletableFuture<Integer>();
        var executor = Executors.newSingleThreadExecutor();
        String proofSql = "SELECT to_jsonb(p)::text FROM payment_journal_proof_history p";
        record CaptureRace(com.fasterxml.jackson.databind.JsonNode result, String proof,
                Future<com.fasterxml.jackson.databind.JsonNode> contender) {}
        try {
            var dispatched = tx.execute(status -> {
                var committed = forward.captureWithGate(command, grant);
                assertThat(committed.path("status").asText()).isEqualTo("SUCCEEDED");
                String proof = db.queryForObject(proofSql, String.class);
                var contender = executor.submit(() -> tx.execute(other -> {
                    competitorPid.complete(db.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return forward.captureWithGate(command, grant);
                }));
                awaitBlockedByCurrentTransaction(db, competitorPid.orTimeout(10, TimeUnit.SECONDS).join());
                assertThat(contender.isDone()).isFalse();

                var observer = new JdbcTemplate(new DriverManagerDataSource(dataSource.getUrl(),
                        dataSource.getUsername(), dataSource.getPassword()));
                assertThat(observer.queryForList(proofSql, String.class)).isEmpty();
                assertThat(observer.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isZero();
                assertThat(observer.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(175);
                return new CaptureRace(committed, proof, contender);
            });
            assertThat(dispatched.contender().get(15, TimeUnit.SECONDS)).isEqualTo(dispatched.result());
            assertThat(db.queryForObject(proofSql, String.class)).isEqualTo(dispatched.proof());
            assertThat(db.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(75);
            assertThat(db.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT resource_version FROM payment_journal_proof_history", Integer.class))
                    .isOne();
            org.mockito.Mockito.verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void historicalProofHttpTimesOutOnDatabaseLockAndRecoversWithoutWrites() throws Exception {
        var dataSource = migratedDatabase("capture_proof_http_timeout", "10");
        var db = new JdbcTemplate(dataSource);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var mode = new PaymentWriteModeRepository(db);
        var json = new ObjectMapper();
        var gate = mock(PaymentOrderGateClient.class);
        var forward = new CanonicalCaptureService(new PaymentEffectRepository(db, mode),
                new CanonicalCaptureReplayRepository(db, json), gate);
        var command = retryCommand(UUID.randomUUID(), "a");
        tx.executeWithoutResult(status -> {
            mode.cutOverToCanonical();
            db.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 175, 0)");
            var grant = new CanonicalCaptureService.VerifiedAttempt("OWNER-1", command.payloadHash(), 1);
            assertThat(forward.captureWithGate(command, grant).path("status").asText()).isEqualTo("SUCCEEDED");
        });
        var tables = List.of("mock_accounts", "payment_obligations", "payment_attempts", "payment_ledger",
                "operation_journal", "payment_journal_proof_history");
        var before = tables.stream().map(table -> db.queryForList(
                "SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY 1", String.class)).toList();

        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(PaymentServiceApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + dataSource.getUrl(),
                        "--spring.datasource.username=" + dataSource.getUsername(),
                        "--spring.datasource.password=" + dataSource.getPassword(), "--spring.flyway.enabled=false",
                        "--PAYMENT_INTERNAL_ORDER_TOKEN=" + ORDER_TOKEN)) {
            var client = HttpClient.newHttpClient();
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + context.getWebServer().getPort()
                            + "/internal/v1/journal-proofs/" + command.intentId() + "/versions/1?operation=CAPTURE"
                            + "&commandId=" + command.commandId()))
                    .timeout(Duration.ofSeconds(6)).header("Authorization", "Bearer " + ORDER_TOKEN)
                    .header("X-Correlation-Id", "trace").GET().build();
            var body = HttpResponse.BodyHandlers.ofString();
            var initial = client.send(request, body);
            assertThat(initial.statusCode()).isEqualTo(200);

            try (var holder = dataSource.getConnection(); var statements = holder.createStatement()) {
                holder.setAutoCommit(false);
                try {
                    statements.execute("LOCK TABLE payment_journal_proof_history IN ACCESS EXCLUSIVE MODE");
                    long start = System.nanoTime();
                    var blocked = client.send(request, body);
                    assertThat(blocked.statusCode()).isEqualTo(503);
                    assertThat(json.readTree(blocked.body()).path("error").path("code").asText())
                            .isEqualTo("SERVICE_UNAVAILABLE");
                    assertThat(Duration.ofNanos(System.nanoTime() - start))
                            .isBetween(Duration.ofSeconds(1), Duration.ofSeconds(6));
                } finally {
                    holder.rollback();
                }
            }
            var recovered = client.send(request, body);
            assertThat(recovered.statusCode()).isEqualTo(200);
            assertThat(json.readTree(recovered.body())).isEqualTo(json.readTree(initial.body()));
        }

        assertThat(tables.stream().map(table -> db.queryForList(
                "SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY 1", String.class)).toList()).isEqualTo(before);
        org.mockito.Mockito.verify(gate).requireAccepted(eq(command), any(UUID.class), any(UUID.class));
    }

    @Test
    void forwardCaptureAccountLockTimeoutLeavesPaymentStateUnchanged() throws Exception {
        var f = effectFixture("capture_account_lock_timeout", 200);
        var command = retryCommand(f.obligation(), "a");
        var grant = new CanonicalCaptureService.VerifiedAttempt("OWNER-1", command.payloadHash(), 1);
        var gate = mock(PaymentOrderGateClient.class);
        var service = new CanonicalCaptureService(f.effects(),
                new CanonicalCaptureReplayRepository(f.jdbc(), new ObjectMapper()), gate);
        var tables = List.of("mock_accounts", "payment_obligations", "payment_attempts",
                "payment_ledger", "operation_journal");
        var before = tables.stream().map(table -> f.jdbc().queryForList(
                "SELECT row_to_json(t)::text FROM " + table + " t ORDER BY 1", String.class)).toList();

        try (var holder = f.jdbc().getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var lock = holder.createStatement();
                    var account = lock.executeQuery("SELECT account_id FROM mock_accounts FOR UPDATE")) {
                assertThat(account.next()).isTrue();
                assertThat(account.getString(1)).isEqualTo("ACCT-1");

                assertThatThrownBy(() -> f.tx().executeWithoutResult(status -> {
                    f.jdbc().execute("SET LOCAL lock_timeout = '250ms'");
                    service.captureWithGate(command, grant);
                })).hasRootCauseInstanceOf(java.sql.SQLException.class)
                        .rootCause().satisfies(error ->
                                assertThat(((java.sql.SQLException) error).getSQLState()).isEqualTo("55P03"));
            } finally {
                holder.rollback();
            }
        }

        org.mockito.Mockito.verifyNoInteractions(gate);
        for (int i = 0; i < tables.size(); i++) {
            String table = tables.get(i);
            assertThat(f.jdbc().queryForList("SELECT row_to_json(t)::text FROM " + table + " t ORDER BY 1", String.class))
                    .as("State of %s after Capture lock timeout", table)
                    .isEqualTo(before.get(i));
        }
    }

    @Test
    void capturePreparationHydratesVerifiedGuardAndReusesOnlyTheSameOpenAttempt() {
        var database = migratedDatabase("capture_prepare", "7");
        var jdbc = new JdbcTemplate(database);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 100, 0)");
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        UUID intentId = UUID.randomUUID();
        String hash = "a".repeat(64);
        var command = new CanonicalCaptureCommand(commandId, "trace", intentId, UUID.randomUUID(), 1, hash,
                "ORDER-1", obligation, attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
        var invocation = new PaymentEffectRepository.Invocation(commandId, intentId, "TX-PREPARE", 1);
        assertThatThrownBy(() -> tx.execute(status -> effects.prepareCapture(command, "OWNER-1", hash, 1, invocation)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("writes are disabled");
        tx.executeWithoutResult(status -> mode.cutOverToCanonical());
        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                effects.lockCaptureForGate(command, "OTHER", hash, 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("verified Order grant");
        tx.executeWithoutResult(status -> {
            effects.lockCaptureForGate(command, "OWNER-1", hash, 1);
            assertThat(jdbc.queryForObject("""
                    SELECT status = 'GUARD_ONLY' AND account_id IS NULL AND amount IS NULL AND currency IS NULL
                    FROM payment_obligations WHERE obligation_id = ?
                    """, Boolean.class, obligation)).isTrue();
            for (String table : List.of("payment_attempts", "payment_ledger", "operation_journal")) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
            }
            assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_obligations", Integer.class)).isZero();
        tx.executeWithoutResult(status -> {
            effects.lockClosureScope("ORDER-1", obligation, "OWNER-1", attempt);
        });
        assertThatThrownBy(() -> tx.execute(status -> effects.prepareCapture(command, "OTHER", hash, 1, invocation)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("verified Order grant");
        assertThatThrownBy(() -> tx.execute(status -> effects.prepareCapture(command, "OWNER-1", hash, 2, invocation)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Previous Attempt");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_obligations", String.class)).isEqualTo("GUARD_ONLY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isZero();

        String paymentId = tx.execute(status -> effects.prepareCapture(command, "OWNER-1", hash, 1, invocation));
        String repeated = tx.execute(status -> effects.prepareCapture(command, "OWNER-1", hash, 1,
                new PaymentEffectRepository.Invocation(commandId, intentId, "TX-RETRY", 1)));
        assertThat(repeated).isEqualTo(paymentId);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_obligations", String.class)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_attempts", String.class)).isEqualTo("IN_PROGRESS");
        UUID newAttempt = UUID.randomUUID();
        var second = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), command.claimToken(),
                1, hash, "ORDER-1", obligation, newAttempt, "OWNER-1", "100", "VND",
                "payment:capture:" + obligation + ":" + newAttempt + ":v1");
        var secondInvocation = new PaymentEffectRepository.Invocation(second.commandId(), second.intentId(), "TX-2", 1);
        assertThatThrownBy(() -> tx.execute(status -> effects.prepareCapture(second, "OWNER-1", hash, 2, secondInvocation)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Previous Attempt");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isZero();
    }

    @Test
    void capturePreflightSerializesWithClosureWhenObligationDoesNotExist() throws Exception {
        var f = effectFixture("capture_gate_scope_race", 100);
        var obligation = UUID.randomUUID();
        var attempt = UUID.randomUUID();
        var command = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-GATE-RACE", obligation, attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
        var competingPid = new CompletableFuture<Integer>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var closure = f.tx().execute(status -> {
                f.effects().lockCaptureForGate(command, "OWNER-1", command.payloadHash(), 1);
                var pending = executor.submit(() -> f.tx().executeWithoutResult(next -> {
                    competingPid.complete(f.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class));
                    f.effects().lockClosureScope(command.orderId(), obligation, "OWNER-1", attempt);
                }));
                awaitBlockedByCurrentTransaction(f.jdbc(), competingPid.orTimeout(10, TimeUnit.SECONDS).join());
                status.setRollbackOnly();
                return pending;
            });
            closure.get(15, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertThat(f.jdbc().queryForObject("""
                SELECT status = 'GUARD_ONLY' AND account_id IS NULL AND amount IS NULL AND currency IS NULL
                FROM payment_obligations WHERE obligation_id = ?
                """, Boolean.class, obligation)).isTrue();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_attempts", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isZero();
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isZero();
    }

    @Test
    void canonicalCaptureHttpQueriesAndReplayUseStoredSnapshotsWithoutNewWrites() throws Exception {
        var f = effectFixture("canonical_capture_http_replay", 200);
        var json = new ObjectMapper();
        var mvc = captureHttp(f.jdbc(), json, "IN_PROGRESS");
        UUID attempt = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        UUID intentId = UUID.randomUUID();
        String key = "payment:capture:" + f.obligation() + ":" + attempt + ":v1";
        var business = new TreeMap<>(Map.of(
                "operation", "CAPTURE", "orderId", "ORDER-1", "obligationId", f.obligation().toString(),
                "attemptId", attempt.toString(), "commandId", commandId.toString(), "intentId", intentId.toString(),
                "ownerPrincipalId", "OWNER-1", "amount", "100.00", "currency", "VND"));
        var wire = json.valueToTree(business);
        var envelope = (com.fasterxml.jackson.databind.node.ObjectNode) wire;
        envelope.remove("operation");
        envelope.put("generation", 1).put("claimToken", UUID.randomUUID().toString()).put("correlationId", "trace")
                .put("payloadHash", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(json.writeValueAsBytes(business))));
        var command = CanonicalCaptureCommand.parse(envelope, commandId.toString(), "trace", key);
        var invocation = new PaymentEffectRepository.Invocation(commandId, intentId, "TX-HTTP-REPLAY", 1);
        String paymentId = f.tx().execute(tx ->
                f.effects().prepareCapture(command, "OWNER-1", command.payloadHash(), 1, invocation));
        String byId = "/internal/v1/payments/" + paymentId;
        var byKey = URI.create("/internal/v1/payments/by-idempotency-key/" + key.replace(":", "%3A"));
        var queryHeaders = orderHeaders("trace");

        var pending = json.readTree(mvc.perform(get(byId).headers(queryHeaders))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertThat(pending.size()).isEqualTo(14);
        assertThat(pending.path("status").asText()).isEqualTo("IN_PROGRESS");
        f.jdbc().update("UPDATE payment_attempts SET status = 'UNKNOWN' WHERE attempt_id = ?", attempt);
        var unknown = json.readTree(mvc.perform(get(byKey).headers(queryHeaders))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertThat(unknown.size()).isEqualTo(14);
        assertThat(unknown.path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(unknown.path("debitEvidence").isNull()).isTrue();

        f.jdbc().update("UPDATE payment_attempts SET status = 'IN_PROGRESS' WHERE attempt_id = ?", attempt);
        f.tx().execute(tx -> f.effects().postCapture("ORDER-1", f.obligation(), "OWNER-1", attempt, invocation));
        String stored = f.jdbc().queryForObject("SELECT response_snapshot::text FROM operation_journal", String.class);
        var snapshot = json.readTree(stored);
        assertThat(snapshot.size()).isEqualTo(14);
        for (var query : List.of(get(byId), get(byKey))) {
            var response = mvc.perform(query.headers(queryHeaders)).andExpect(status().isOk()).andReturn().getResponse();
            assertThat(json.readTree(response.getContentAsByteArray())).isEqualTo(snapshot);
        }
        mvc.perform(get(byId)).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/payments/NO-SUCH-PAYMENT").headers(queryHeaders)).andExpect(status().isNotFound());
        var postHeaders = headers(key, commandId.toString(), "trace");
        String captureBody = envelope.toString();
        for (int replayNumber = 1; replayNumber <= 10; replayNumber++) {
            var replay = mvc.perform(post("/internal/v1/payments/captures").headers(postHeaders).content(captureBody))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(json.readTree(replay.getContentAsByteArray()))
                    .as("Capture replay %d", replayNumber)
                    .isEqualTo(snapshot);
        }
        var invalidHash = envelope.deepCopy().put("payloadHash", "b".repeat(64));
        mvc.perform(post("/internal/v1/payments/captures").headers(postHeaders).content(invalidHash.toString()))
                .andExpect(status().isBadRequest());
        business.put("ownerPrincipalId", "OTHER");
        var wrongPrincipal = envelope.deepCopy().put("ownerPrincipalId", "OTHER")
                .put("payloadHash", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(json.writeValueAsBytes(business))));
        mvc.perform(post("/internal/v1/payments/captures").headers(postHeaders).content(wrongPrincipal.toString()))
                .andExpect(status().isNotFound());
        assertThat(f.jdbc().queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(f.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isOne();
        assertThat(f.jdbc().queryForList("SELECT response_snapshot::text FROM operation_journal", String.class))
                .containsExactly(stored);
    }

    @Test
    void legacyHttpReplaySurvivesCanonicalCutoverButNewCaptureCannotWrite() throws Exception {
        var db = migratedDatabase("legacy_http_cutover", "7");
        var isolated = new JdbcTemplate(db);
        var json = new ObjectMapper();
        var mvc = captureHttp(isolated, json, "SUCCEEDED");
        String oldOrder = "ORDER-LEGACY-HTTP";
        String newOrder = "ORDER-NEW-HTTP";
        String path = "/internal/v1/payments/captures";
        var oldHeaders = headers(key(oldOrder), "cmd-old", "trace-old");
        byte[] oldBody = json.writeValueAsBytes(request(oldOrder, "100.00", "VND", "cmd-old", "trace-old"));
        var created = mvc.perform(post(path).headers(oldHeaders).content(oldBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readTree(created).path("status").asText()).isEqualTo("SUCCEEDED");
        var legacyBefore = isolated.queryForList("SELECT to_jsonb(c)::text FROM captures c", String.class);
        var guardBefore = isolated.queryForList(
                "SELECT to_jsonb(g)::text FROM payment_legacy_capture_guards g", String.class);

        var mode = new PaymentWriteModeRepository(isolated);
        new TransactionTemplate(new DataSourceTransactionManager(db))
                .executeWithoutResult(tx -> mode.cutOverToCanonical());

        var replay = mvc.perform(post(path).headers(oldHeaders).content(oldBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readTree(replay)).isEqualTo(json.readTree(created));
        byte[] newBody = json.writeValueAsBytes(request(newOrder, "100.00", "VND", "cmd-new", "trace-new"));
        mvc.perform(post(path).headers(headers(key(newOrder), "cmd-new", "trace-new")).content(newBody))
                .andExpect(status().isInternalServerError());
        assertThat(isolated.queryForList("SELECT to_jsonb(c)::text FROM captures c", String.class))
                .isEqualTo(legacyBefore);
        assertThat(isolated.queryForList("SELECT to_jsonb(g)::text FROM payment_legacy_capture_guards g", String.class))
                .isEqualTo(guardBefore);
        for (String table : List.of("payment_obligations", "payment_attempts", "payment_ledger", "operation_journal")) {
            assertThat(isolated.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
    }

    private org.springframework.test.web.servlet.MockMvc captureHttp(JdbcTemplate database, ObjectMapper json,
            String legacyOutcome) {
        var legacy = new PaymentCaptureService(new CaptureRepository(database), legacyOutcome);
        var repository = new CanonicalCaptureReplayRepository(database, json);
        return MockMvcBuilders.standaloneSetup(
                        new PaymentController(legacy, repository, json, application.getBean(Validator.class)))
                .setControllerAdvice(new PaymentErrorHandler())
                .addInterceptors(application.getBean("paymentOrderAuthentication", HandlerInterceptor.class))
                .build();
    }

    @Test
    void captureReplayRequiresVerifiedBindingAndReturnsOnlyTheStoredFinalSnapshot() throws Exception {
        var fixture = effectFixture("canonical_capture_replay", 200);
        var attempt = insertAttempt(fixture.jdbc(), fixture.obligation(), 1, false);
        var invocation = captureInvocation(fixture.jdbc(), attempt);
        String key = "KEY-" + attempt;
        var command = new CanonicalCaptureCommand(invocation.commandId(), "trace", invocation.intentId(),
                UUID.randomUUID(), 1, "a".repeat(64), "ORDER-1", fixture.obligation(), attempt, "OWNER-1",
                "100.0", "VND", key);
        var mapper = new ObjectMapper();
        var replay = new CanonicalCaptureReplayRepository(fixture.jdbc(), mapper);
        assertThat(replay.replay(command, "OWNER-1")).isEmpty();
        assertThat(replay.replayForAuthenticatedOrder(command)).isEmpty();
        String paymentId = "PAY-" + attempt;
        var pending = replay.queryByPaymentId(paymentId, "OWNER-1");
        assertThat(pending).isEqualTo(replay.queryByIdempotencyKey(key, "OWNER-1"));
        assertThat(pending.size()).isEqualTo(14);
        assertThat(pending.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(pending.path("debitEvidence").isNull()).isTrue();
        assertThat(pending.path("capturedAt").isNull()).isTrue();
        assertThat(pending.path("retryable").booleanValue()).isFalse();
        fixture.jdbc().update("UPDATE payment_attempts SET status = 'UNKNOWN' WHERE attempt_id = ?", attempt);
        assertThat(replay.queryByIdempotencyKey(key, "OWNER-1").path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(replay.replay(command, "OWNER-1")).isEmpty();
        fixture.jdbc().update("UPDATE payment_attempts SET status = 'IN_PROGRESS' WHERE attempt_id = ?", attempt);
        assertThatThrownBy(() -> replay.replay(command, "OTHER"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("PAYMENT_NOT_FOUND"));
        assertThatThrownBy(() -> replay.queryByPaymentId(paymentId, "OTHER"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("PAYMENT_NOT_FOUND"));
        assertThatThrownBy(() -> replay.queryByIdempotencyKey("missing-key", "OWNER-1"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("PAYMENT_NOT_FOUND"));
        assertThatThrownBy(() -> replay.queryByIdempotencyKey("invalid key", "OWNER-1"))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_ERROR"));

        fixture.tx().execute(status -> fixture.effects().postCapture("ORDER-1", fixture.obligation(), "OWNER-1",
                attempt, invocation));
        String snapshot = fixture.jdbc().queryForObject("SELECT response_snapshot::text FROM operation_journal",
                String.class);
        var balance = fixture.jdbc().queryForMap("SELECT balance, version FROM mock_accounts");
        assertThat(replay.replay(command, "OWNER-1")).contains(mapper.readTree(snapshot));
        assertThat(replay.replayForAuthenticatedOrder(command)).contains(mapper.readTree(snapshot));
        assertThat(replay.queryByPaymentId(paymentId, "OWNER-1")).isEqualTo(mapper.readTree(snapshot));
        assertThat(replay.queryByIdempotencyKey(key, "OWNER-1")).isEqualTo(mapper.readTree(snapshot));
        var mismatched = new CanonicalCaptureCommand(command.commandId(), "new-trace", command.intentId(),
                UUID.randomUUID(), 2, "b".repeat(64), command.orderId(), command.obligationId(), command.attemptId(),
                command.ownerPrincipalId(), command.amount(), command.currency(), key);
        assertThatThrownBy(() -> replay.replay(mismatched, "OWNER-1"))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThatThrownBy(() -> replay.replayForAuthenticatedOrder(mismatched))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        var wrongPrincipal = new CanonicalCaptureCommand(command.commandId(), command.correlationId(),
                command.intentId(), command.claimToken(), command.generation(), command.payloadHash(),
                command.orderId(), command.obligationId(), command.attemptId(), "OTHER",
                command.amount(), command.currency(), command.idempotencyKey());
        assertThatThrownBy(() -> replay.replayForAuthenticatedOrder(wrongPrincipal))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo("PAYMENT_NOT_FOUND"));
        assertThat(fixture.jdbc().queryForMap("SELECT balance, version FROM mock_accounts")).isEqualTo(balance);
        assertThat(fixture.jdbc().queryForObject("SELECT count(*) FROM payment_ledger", Integer.class)).isOne();
        assertThat(fixture.jdbc().queryForList("SELECT response_snapshot::text FROM operation_journal", String.class))
                .containsExactly(snapshot);
    }

    private record EffectFixture(JdbcTemplate jdbc, TransactionTemplate tx, PaymentEffectRepository effects,
            UUID obligation) {}

    private static EffectFixture effectFixture(String schema, int balance) {
        var database = migratedDatabase(schema, "7");
        var jdbc = new JdbcTemplate(database);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        var mode = new PaymentWriteModeRepository(jdbc);
        tx.executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', ?, 0)", balance);
        var obligation = UUID.randomUUID();
        insertObligation(jdbc, obligation, "ORDER-1", "OWNER-1");
        return new EffectFixture(jdbc, tx, new PaymentEffectRepository(jdbc, mode), obligation);
    }

    private static PaymentEffectRepository.Invocation captureInvocation(JdbcTemplate jdbc, UUID attempt) {
        return jdbc.queryForObject("SELECT command_id, intent_id FROM payment_attempts WHERE attempt_id = ?",
                (rs, row) -> new PaymentEffectRepository.Invocation(rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class), "TX-" + attempt, 1), attempt);
    }

    private static void insertObligation(JdbcTemplate jdbc, UUID id, String order, String owner) {
        jdbc.update("""
                INSERT INTO payment_obligations
                    (obligation_id, order_id, owner_principal_id, account_id, amount, currency, status)
                VALUES (?, ?, ?, 'ACCT-1', 100, 'VND', 'ACTIVE')
                """, id, order, owner);
    }

    private static UUID insertAttempt(JdbcTemplate jdbc, UUID obligation, int ordinal, boolean successful) {
        var attempt = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_attempts (attempt_id, payment_id, obligation_id, ordinal, command_id,
                    intent_id, idempotency_key, payload_hash, hash_schema_version, amount, currency,
                    status, debit_evidence, completed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, repeat('a', 64), 'canonical-v1', 100, 'VND',
                    ?, ?, CASE WHEN ? THEN clock_timestamp() END)
                """, attempt, "PAY-" + attempt, obligation, ordinal, UUID.randomUUID(), UUID.randomUUID(), "KEY-" + attempt,
                successful ? "SUCCEEDED" : "IN_PROGRESS", successful ? "POSTED" : null, successful);
        return attempt;
    }

    private static void setSuccessfulAttempt(JdbcTemplate jdbc, UUID obligation, UUID attempt) {
        jdbc.update("UPDATE payment_obligations SET successful_attempt_id = ? WHERE obligation_id = ?", attempt, obligation);
    }

    private static void awaitBlockedByCurrentTransaction(JdbcTemplate jdbc, int otherPid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))",
                    Boolean.class, otherPid))) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Competing transaction did not wait for the payment write mode lock");
    }

    private int guardCount(String orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM payment_legacy_capture_guards WHERE order_id = ?",
                Integer.class, orderId);
    }

    private static void insertLegacy(JdbcTemplate target, String orderId, String status) {
        target.update("""
                INSERT INTO captures (payment_id, order_id, idempotency_key, payload_hash, amount, currency,
                                      status, mock_transaction_id, failure_code, completed_at)
                VALUES (?, ?, ?, ?, 100.00, 'VND', ?, ?, ?,
                        CASE WHEN ? IN ('SUCCEEDED', 'FAILED') THEN clock_timestamp() END)
                """, "PAY-" + orderId, orderId, "payment:capture:" + orderId + ":v1", "a".repeat(64), status,
                "SUCCEEDED".equals(status) ? UUID.randomUUID() : null,
                "FAILED".equals(status) ? "LEGACY_FAILURE" : null, status);
    }

    @Test
    void capturesSuccessfullyAndPersistsAuthoritativeResult() {
        var response = capture("ORDER-001", "250000.00", "VND", "cmd-001", "corr-001");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo("SUCCEEDED");
        assertThat(response.getBody().amount()).isEqualTo("250000.00");
        assertThat(response.getBody().currency()).isEqualTo("VND");
        assertThat(response.getBody().capturedAt()).isNotNull();
        assertThat(count()).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM captures WHERE order_id = 'ORDER-001'", String.class))
                .isEqualTo("SUCCEEDED");
    }

    @Test
    void sameKeyAndPayloadReplaysTheOriginalCapture() {
        var first = capture("ORDER-002", "100.00", "VND", "cmd-002", "corr-002");
        var replay = capture("ORDER-002", "100.00", "VND", "cmd-002", "corr-002");

        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(count()).isOne();
    }

    @Test
    void sameKeyWithDifferentPayloadReturnsConflict() {
        capture("ORDER-003", "100.00", "VND", "cmd-003", "corr-003");

        var response = captureError("ORDER-003", "101.00", "VND", "cmd-003", "corr-003",
                key("ORDER-003"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().error().code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(count()).isOne();
    }

    @Test
    void concurrentRequestsWithTheSameKeyCreateOneCapture() throws Exception {
        int requests = 8;
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(requests);
        try {
            List<Future<CaptureResponse>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    var response = capture("ORDER-004", "900.00", "VND", "cmd-004", "corr-004");
                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
                    return response.getBody();
                }));
            }
            start.countDown();
            Set<String> paymentIds = new java.util.HashSet<>();
            for (Future<CaptureResponse> future : futures) {
                paymentIds.add(future.get().paymentId());
            }
            assertThat(paymentIds).hasSize(1);
            assertThat(count()).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void differentKeyForTheSameOrderIsRejectedBeforeCreatingAnotherCapture() {
        capture("ORDER-005", "100.00", "VND", "cmd-005", "corr-005");

        var response = captureError("ORDER-005", "100.00", "VND", "cmd-005", "corr-005",
                "payment:capture:ORDER-005:v2");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_ERROR");
        assertThat(count()).isOne();
    }

    @Test
    void rejectsInvalidMoneyAndCurrency() {
        List<Map<String, String>> invalid = List.of(
                Map.of("amount", "0", "currency", "VND"),
                Map.of("amount", "-1.00", "currency", "VND"),
                Map.of("amount", "1.001", "currency", "VND"),
                Map.of("amount", "1234567890123.00", "currency", "VND"),
                Map.of("amount", "100.00", "currency", "USD"));

        int sequence = 0;
        for (Map<String, String> value : invalid) {
            String order = "INVALID-" + sequence++;
            var response = captureError(order, value.get("amount"), value.get("currency"),
                    "cmd-invalid", "corr-invalid", key(order));
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(count()).isZero();
    }

    @Test
    void rejectsJsonNumberForAmount() {
        String orderId = "ORDER-NUMBER";
        var headers = headers(key(orderId), "cmd-number", "corr-number");
        String body = """
                {"commandId":"cmd-number","orderId":"ORDER-NUMBER","amount":100.00,
                 "currency":"VND","correlationId":"corr-number"}
                """;

        var response = http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(body, headers), ErrorResponse.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(count()).isZero();
    }

    @Test
    void queriesCaptureByPaymentIdAndIdempotencyKey() {
        var created = capture("ORDER-006", "700.00", "VND", "cmd-006", "corr-006").getBody();
        assertThat(created).isNotNull();

        var query = new HttpEntity<Void>(orderHeaders("corr-006"));
        var byId = http.exchange("/internal/v1/payments/{paymentId}", HttpMethod.GET, query,
                CaptureResponse.class, created.paymentId());
        var byKey = http.exchange("/internal/v1/payments/by-idempotency-key/{key}", HttpMethod.GET, query,
                CaptureResponse.class, created.idempotencyKey());

        assertThat(byId.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(byKey.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(byId.getBody()).isEqualTo(created);
        assertThat(byKey.getBody()).isEqualTo(created);
    }

    @Test
    void canonicalCaptureChecksEnvelopeBeforeAuthorityAndDoesNotWrite() {
        String command = "00000002-0000-4000-8000-000000000004";
        String obligation = "00000004-0000-4000-8000-000000000001";
        String attempt = "00000003-0000-4000-8000-000000000001";
        String key = "payment:capture:" + obligation + ":" + attempt + ":v1";
        String hash = "3ae753ef9fc173a5d0ad5e38a196a779bd3cd593435ea8519145c222a688ccdf";
        String body = """
                {"commandId":"%s","correlationId":"trace-1","intentId":"00000001-0000-4000-8000-000000000004",
                 "claimToken":"abcdef01-0000-4000-8000-000000000001","generation":7,"payloadHash":"%s",
                 "orderId":"ORD-001","obligationId":"%s","attemptId":"%s","ownerPrincipalId":"USER-001",
                 "amount":"250000.00","currency":"VND"}
                """.formatted(command, hash, obligation, attempt);
        assertCanonicalCaptureError(body, headers(key, command, "trace-1"),
                HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE");
        assertCanonicalCaptureError(body.replace("250000.00", "250000.0"), headers(key, command, "trace-1"),
                HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD_HASH");
        assertCanonicalCaptureError(body.replace("abcdef01", "ABCDEF01"), headers(key, command, "trace-1"),
                HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertCanonicalCaptureError(body.replace("\"generation\":7", "\"generation\":7.0"),
                headers(key, command, "trace-1"), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertCanonicalCaptureError(body, headers(key.replace(attempt, command), command, "trace-1"),
                HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertCanonicalCaptureError(body.replace(hash, "a".repeat(64)), headers(key, command, "trace-2"),
                HttpStatus.BAD_REQUEST, "HEADER_BODY_MISMATCH");
        assertCanonicalCaptureError(body.replace("\"generation\":7", "\"generation\":7,\"generation\":7"),
                headers(key, command, "trace-1"), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");

        assertThat(count()).isZero();
        for (String table : List.of("payment_obligations", "payment_attempts", "payment_ledger", "operation_journal")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
    }

    private void assertCanonicalCaptureError(String body, HttpHeaders headers, HttpStatus status, String code) {
        var response = http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(body, headers), ErrorResponse.class);
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody().error().code()).isEqualTo(code);
    }

    @Test
    void captureRejectsMissingWrongAndRepeatedCredentialsBeforeWriting() {
        String orderId = "ORDER-AUTH";
        for (var credentials : List.of(List.<String>of(), List.of("Bearer " + "x".repeat(43)),
                List.of("Bearer " + ORDER_TOKEN, "Bearer " + ORDER_TOKEN))) {
            var headers = headers(key(orderId), "cmd-auth", "corr-auth");
            headers.remove(HttpHeaders.AUTHORIZATION);
            credentials.forEach(value -> headers.add(HttpHeaders.AUTHORIZATION, value));
            var response = http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                    new HttpEntity<>(request(orderId, "100.00", "VND", "cmd-auth", "corr-auth"), headers),
                    ErrorResponse.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
            assertThat(response.getBody().error().code()).isEqualTo("UNAUTHENTICATED");
        }
        assertThat(count()).isZero();
    }

    @Test
    void captureRejectsAmbiguousTracingAndHeaderBodyMismatchBeforeWriting() {
        String orderId = "ORDER-TRACE";
        var body = request(orderId, "100.00", "VND", "cmd-trace", "corr-trace");
        for (var header : List.of("X-Correlation-Id", "X-Command-Id", "Idempotency-Key")) {
            var headers = headers(key(orderId), "cmd-trace", "corr-trace");
            headers.add(header, headers.getFirst(header));
            var response = http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                    new HttpEntity<>(body, headers), ErrorResponse.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_ERROR");
        }
        var mismatch = http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(body, headers(key(orderId), "cmd-trace", "corr-other")), ErrorResponse.class);
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mismatch.getBody().error().code()).isEqualTo("HEADER_BODY_MISMATCH");
        assertThat(mismatch.getBody().error().correlationId()).isEqualTo("corr-other");
        assertThat(count()).isZero();
    }

    @Test
    void captureQueriesRequireOrderCredentialsBeforeReturningStoredResult() {
        var created = capture("ORDER-QUERY-AUTH", "100.00", "VND", "cmd-query", "corr-query").getBody();
        assertThat(created).isNotNull();
        for (String path : List.of("/internal/v1/payments/" + created.paymentId(),
                "/internal/v1/payments/by-idempotency-key/" + created.idempotencyKey())) {
            var denied = http.getForEntity(path, ErrorResponse.class);
            assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(denied.getBody().error().code()).isEqualTo("UNAUTHENTICATED");
        }
    }

    private org.springframework.http.ResponseEntity<CaptureResponse> capture(String orderId, String amount,
            String currency, String commandId, String correlationId) {
        return http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(request(orderId, amount, currency, commandId, correlationId),
                        headers(key(orderId), commandId, correlationId)),
                CaptureResponse.class);
    }

    private org.springframework.http.ResponseEntity<ErrorResponse> captureError(String orderId, String amount,
            String currency, String commandId, String correlationId, String key) {
        return http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(request(orderId, amount, currency, commandId, correlationId),
                        headers(key, commandId, correlationId)),
                ErrorResponse.class);
    }

    private static Map<String, String> request(String orderId, String amount, String currency,
            String commandId, String correlationId) {
        return Map.of("commandId", commandId, "orderId", orderId, "amount", amount,
                "currency", currency, "correlationId", correlationId);
    }

    private static HttpHeaders headers(String key, String command, String correlation) {
        var headers = orderHeaders(correlation);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        headers.set("X-Command-Id", command);
        return headers;
    }

    private static HttpHeaders orderHeaders(String correlation) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(ORDER_TOKEN);
        headers.set("X-Correlation-Id", correlation);
        return headers;
    }

    private static String key(String orderId) {
        return "payment:capture:" + orderId + ":v1";
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM captures", Integer.class);
    }
}
