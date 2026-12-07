package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.example.orderworkflow.payment.api.PaymentDtos.CaptureResponse;
import com.example.orderworkflow.payment.api.PaymentDtos.ErrorResponse;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;

@Testcontainers
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.health.rabbit.enabled=false")
class PaymentCaptureIntegrationTests {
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

    @BeforeEach
    void clearCaptures() {
        jdbc.update("DELETE FROM payment_legacy_capture_guards");
        jdbc.update("DELETE FROM captures");
    }

    @Test
    void upgradePreservesEveryLegacyCaptureAndBackfillsGuards() {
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
            insertLegacy(legacy, "ORDER-" + status, status);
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
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).target("3").load().migrate();
        String separator = POSTGRES.getJdbcUrl().contains("?") ? "&" : "?";
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl() + separator + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());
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
        var headers = headers(key(orderId));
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

        var byId = http.getForEntity("/internal/v1/payments/{paymentId}", CaptureResponse.class,
                created.paymentId());
        var byKey = http.getForEntity("/internal/v1/payments/by-idempotency-key/{key}",
                CaptureResponse.class, created.idempotencyKey());

        assertThat(byId.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(byKey.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(byId.getBody()).isEqualTo(created);
        assertThat(byKey.getBody()).isEqualTo(created);
    }

    private org.springframework.http.ResponseEntity<CaptureResponse> capture(String orderId, String amount,
            String currency, String commandId, String correlationId) {
        return http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(request(orderId, amount, currency, commandId, correlationId), headers(key(orderId))),
                CaptureResponse.class);
    }

    private org.springframework.http.ResponseEntity<ErrorResponse> captureError(String orderId, String amount,
            String currency, String commandId, String correlationId, String key) {
        return http.exchange("/internal/v1/payments/captures", HttpMethod.POST,
                new HttpEntity<>(request(orderId, amount, currency, commandId, correlationId), headers(key)),
                ErrorResponse.class);
    }

    private static Map<String, String> request(String orderId, String amount, String currency,
            String commandId, String correlationId) {
        return Map.of("commandId", commandId, "orderId", orderId, "amount", amount,
                "currency", currency, "correlationId", correlationId);
    }

    private static HttpHeaders headers(String key) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        headers.set("X-Correlation-Id", "corr-test");
        return headers;
    }

    private static String key(String orderId) {
        return "payment:capture:" + orderId + ":v1";
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM captures", Integer.class);
    }
}
