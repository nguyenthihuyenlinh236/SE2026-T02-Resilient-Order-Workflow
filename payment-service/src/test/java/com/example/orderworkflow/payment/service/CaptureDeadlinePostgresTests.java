package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

class CaptureDeadlinePostgresTests {
    private static PostgreSQLContainer<?> postgres;
    private static String url;
    private static String user;
    private static String password;

    private final AtomicLong elapsed = new AtomicLong();
    private final PaymentOrderGateClient gate = mock(PaymentOrderGateClient.class);
    private final PaymentAttemptAuthorityClient authority = mock(PaymentAttemptAuthorityClient.class);
    private DriverManagerDataSource database;
    private JdbcTemplate jdbc;
    private CanonicalCaptureCommand command;

    @BeforeAll
    static void connect() {
        url = System.getenv("PAYMENT_FIXTURE_JDBC");
        if (url != null) {
            user = System.getenv("PAYMENT_FIXTURE_USER");
            password = System.getenv().getOrDefault("PGPASSWORD", "");
            return;
        }
        postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        url = postgres.getJdbcUrl();
        user = postgres.getUsername();
        password = postgres.getPassword();
    }

    @AfterAll
    static void disconnect() {
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void seed() {
        String schema = "capture_deadline_" + UUID.randomUUID().toString().replace("-", "");
        database = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                user, password);
        Flyway.configure().dataSource(database).defaultSchema(schema).load().migrate();
        jdbc = new JdbcTemplate(database);
        var mode = new PaymentWriteModeRepository(jdbc);
        new TransactionTemplate(new DataSourceTransactionManager(database))
                .executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'owner', 'VND', 175, 0)");
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        command = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt, "owner", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
        when(authority.lookup(eq(command), any())).thenReturn(
                new CanonicalCaptureService.VerifiedAttempt("owner", command.payloadHash(), 1));
    }

    @Test
    void exhaustedPoolFailsBeforeAuthorityOrEffect() throws Exception {
        var config = new HikariConfig();
        config.setDataSource(database);
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(250);
        try (var pool = new HikariDataSource(config); var held = pool.getConnection()) {
            assertUnavailable(adapter(new DataSourceTransactionManager(pool), System::nanoTime));
        }
        verifyNoInteractions(authority, gate);
        assertRolledBack();
    }

    @Test
    void cumulativeSqlWaitsCancelSecondStatementWithinEffectBudget() {
        jdbc.execute("CREATE SEQUENCE effect_wait_steps");
        jdbc.execute("""
                CREATE FUNCTION wait_for_effect() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_TABLE_NAME = 'payment_obligations' THEN
                        PERFORM nextval('effect_wait_steps');
                        PERFORM pg_sleep(0.65);
                    ELSE
                        PERFORM nextval('effect_wait_steps');
                        PERFORM pg_sleep(0.80);
                        PERFORM nextval('effect_wait_steps');
                    END IF;
                    RETURN NEW;
                END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER wait_before_hydration BEFORE UPDATE ON payment_obligations
                FOR EACH ROW WHEN (OLD.status = 'GUARD_ONLY' AND NEW.status = 'ACTIVE')
                EXECUTE FUNCTION wait_for_effect()
                """);
        jdbc.execute("""
                CREATE TRIGGER wait_before_attempt BEFORE INSERT ON payment_attempts
                FOR EACH ROW EXECUTE FUNCTION wait_for_effect()
                """);

        assertUnavailable(adapter(new DataSourceTransactionManager(database), System::nanoTime));
        // Sequences survive rollback. The second wait started, but PostgreSQL interrupted it.
        assertThat(jdbc.queryForObject("SELECT last_value FROM effect_wait_steps", Long.class)).isEqualTo(2);
        assertRolledBack();
    }

    @Test
    void deadlineExpiresBeforeCommitAndRollsBackWrittenEffect() {
        doAnswer(call -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public int getOrder() { return 0; }

                @Override
                public void beforeCommit(boolean readOnly) {
                    assertThat(count("payment_ledger")).isOne();
                    assertThat(count("operation_journal")).isOne();
                    assertThat(count("payment_journal_proof_history")).isOne();
                    elapsed.set(Duration.ofMillis(1251).toNanos());
                }
            });
            return null;
        }).when(gate).requireAccepted(eq(command), any(), any(), any());

        assertUnavailable(adapter(new DataSourceTransactionManager(database), elapsed::get));
        assertRolledBack();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateOrLostCommitReturnsUnavailableAndExactReplayResolvesOneDebit(boolean loseAcknowledgment) {
        var snapshot = new AtomicReference<JsonNode>();
        var journal = new CanonicalCaptureReplayRepository(jdbc, new ObjectMapper());
        var manager = new DataSourceTransactionManager(database) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                    super.doCommit(status);
                    return;
                }
                snapshot.set(journal.replayForAuthenticatedOrder(command).orElseThrow());
                super.doCommit(status);
                if (loseAcknowledgment) throw new TransactionSystemException("Fixture lost commit acknowledgment");
                elapsed.set(Duration.ofMillis(1251).toNanos());
            }
        };
        var adapter = adapter(manager, elapsed::get);

        assertUnavailable(adapter);
        assertThat(snapshot.get().path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(adapter.captureAuthenticated(command)).isEqualTo(snapshot.get());
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(75);
        assertThat(count("payment_ledger")).isOne();
        assertThat(count("operation_journal")).isOne();
        assertThat(count("payment_journal_proof_history")).isOne();
        verify(gate, times(1)).requireAccepted(eq(command), any(), any(), any());
        verify(authority, times(1)).lookup(eq(command), any());
    }

    private ExperimentalCaptureAttemptAdapter adapter(DataSourceTransactionManager manager,
            LongSupplier clock) {
        var journal = new CanonicalCaptureReplayRepository(jdbc, new ObjectMapper());
        var effects = new PaymentEffectRepository(jdbc, new PaymentWriteModeRepository(jdbc));
        return new ExperimentalCaptureAttemptAdapter(manager, journal, authority,
                new CanonicalCaptureService(effects, journal, gate), clock);
    }

    private void assertUnavailable(ExperimentalCaptureAttemptAdapter adapter) {
        assertThatThrownBy(() -> adapter.captureAuthenticated(command)).isInstanceOfSatisfying(PaymentException.class,
                error -> {
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.code()).isEqualTo("SERVICE_UNAVAILABLE");
                });
    }

    private void assertRolledBack() {
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(175);
        for (String table : new String[] {"payment_obligations", "payment_attempts", "payment_ledger",
                "operation_journal", "payment_journal_proof_history"}) {
            assertThat(count(table)).as(table).isZero();
        }
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
