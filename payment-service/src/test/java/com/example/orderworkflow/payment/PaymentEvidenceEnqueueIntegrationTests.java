package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalCaptureService;
import com.example.orderworkflow.payment.service.PaymentException;
import com.example.orderworkflow.payment.service.PaymentOrderGateClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.SQLException;
import java.util.UUID;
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
