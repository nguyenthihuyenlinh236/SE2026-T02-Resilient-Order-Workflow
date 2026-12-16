package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Launched explicitly by forward_capture_https.py with a fresh Payment database. */
class ForwardCaptureHttpsIT {
    @Test
    void captureRollsBackOnRealGateDenialTimeoutAndLostAccepted() throws Exception {
        var database = new DriverManagerDataSource(env("PAYMENT_FIXTURE_JDBC"), env("PAYMENT_FIXTURE_USER"),
                System.getenv().getOrDefault("PGPASSWORD", ""));
        Flyway.configure().dataSource(database).load().migrate();
        var jdbc = new JdbcTemplate(database);
        var manager = new DataSourceTransactionManager(database);
        var mode = new PaymentWriteModeRepository(jdbc);
        new TransactionTemplate(manager).executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'owner', 'VND', 175, 0)");

        var json = new ObjectMapper();
        var wire = Path.of(env("PAYMENT_FIXTURE_REQUEST"));
        var envelope = (ObjectNode) json.readTree(Files.readAllBytes(wire));
        String key = "payment:capture:" + envelope.path("obligationId").asText()
                + ":" + envelope.path("attemptId").asText() + ":v1";
        var command = CanonicalCaptureCommand.parse(envelope, envelope.path("commandId").asText(), "trace", key);
        var stale = CanonicalCaptureCommand.parse(envelope.deepCopy().put("generation", 6),
                command.commandId().toString(), "trace", key);
        var grant = new CanonicalCaptureService.VerifiedAttempt("owner", command.payloadHash(), 1);
        var gate = new PaymentOrderGateClient(env("PAYMENT_FIXTURE_GATE"), env("PAYMENT_FIXTURE_TOKEN"), 1000, 4000);
        var service = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode),
                new CanonicalCaptureReplayRepository(jdbc, json), gate);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(interceptor);
        var forward = (CanonicalCaptureService) proxy.getProxy();
        var faultMode = Path.of(env("PAYMENT_FIXTURE_MODE"));

        assertRejected(forward, stale, grant, "GATE_DENIED");
        assertRolledBack(jdbc);
        for (String fault : List.of("timeout", "drop")) {
            Files.writeString(faultMode, fault);
            assertRejected(forward, command, grant, "SERVICE_UNAVAILABLE");
            assertRolledBack(jdbc);
        }

        Files.writeString(faultMode, "pass");
        var committed = forward.captureWithGate(command, grant);
        assertThat(committed.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(committed.path("debitEvidence").asText()).isEqualTo("POSTED");
        assertThat(forward.captureWithGate(command, grant)).isEqualTo(committed);
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(75);
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_ledger", java.util.UUID.class))
                .containsExactly(command.attemptId());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_journal_proof_history", java.util.UUID.class))
                .containsExactly(command.attemptId());
    }

    @Test
    void experimentalAdapterReplaysAndRollsBackWithHttpsFixtures() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(env("PAYMENT_FIXTURE_JDBC"));
        config.setUsername(env("PAYMENT_FIXTURE_USER"));
        config.setPassword(System.getenv().getOrDefault("PGPASSWORD", ""));
        // One pool serves both transactions, so use the narrower replay phase cap.
        config.setConnectionTimeout(250);
        config.setMaximumPoolSize(2);
        config.addDataSourceProperty("socketTimeout", "5");
        try (var database = new HikariDataSource(config)) {
            exercise(database);
        }
    }

    private void exercise(HikariDataSource database) throws Exception {
        Flyway.configure().dataSource(database).load().migrate();
        var jdbc = new JdbcTemplate(database);
        var manager = new DataSourceTransactionManager(database);
        var mode = new PaymentWriteModeRepository(jdbc);
        new TransactionTemplate(manager).executeWithoutResult(status -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'owner', 'VND', 175, 0)");

        var json = new ObjectMapper();
        var wire = Path.of(env("PAYMENT_FIXTURE_REQUEST"));
        var envelope = (ObjectNode) json.readTree(Files.readAllBytes(wire));
        String key = "payment:capture:" + envelope.path("obligationId").asText()
                + ":" + envelope.path("attemptId").asText() + ":v1";
        var command = CanonicalCaptureCommand.parse(envelope, envelope.path("commandId").asText(), "trace", key);
        var stale = CanonicalCaptureCommand.parse(envelope.deepCopy().put("generation", 6),
                command.commandId().toString(), "trace", key);
        String token = env("PAYMENT_FIXTURE_TOKEN");
        var gate = measuredGate(env("PAYMENT_FIXTURE_GATE"), token, "fault-proxy");
        var journal = new CanonicalCaptureReplayRepository(jdbc, json);
        var service = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode), journal, gate);
        var authority = new PaymentAttemptAuthorityClient(env("PAYMENT_FIXTURE_AUTHORITY"), token,
                Duration.ofMillis(500));
        var forward = new ExperimentalCaptureAttemptAdapter(manager, journal, authority, service);
        var faultMode = Path.of(env("PAYMENT_FIXTURE_MODE"));

        // The existing cold Gate denial is a separate baseline, outside the 5 s experiment.
        Files.writeString(faultMode, "pass");
        var baselineGate = new PaymentOrderGateClient(env("PAYMENT_FIXTURE_GATE"), token, 1000, 4000);
        var baseline = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode), journal, baselineGate);
        assertThatThrownBy(() -> new TransactionTemplate(manager).execute(status -> baseline.captureWithGate(stale,
                new CanonicalCaptureService.VerifiedAttempt("owner", stale.payloadHash(), 1))))
                .isInstanceOfSatisfying(PaymentException.class, error -> assertThat(error.code()).isEqualTo("GATE_DENIED"));
        assertRolledBack(jdbc);

        for (String fault : List.of("authority-mismatch", "authority-timeout")) {
            Files.writeString(faultMode, fault);
            assertRejected(forward, command, fault);
            assertRolledBack(jdbc);
        }
        for (String fault : List.of("timeout", "drop")) {
            Files.writeString(faultMode, fault);
            assertRejected(forward, command, "gate-" + fault);
            assertRolledBack(jdbc);
        }

        Files.writeString(faultMode, "pass");
        String realGate = System.getenv().getOrDefault("PAYMENT_FIXTURE_REAL_GATE", "");
        boolean integrated = !realGate.isBlank();
        var successGate = measuredGate(integrated ? realGate : env("PAYMENT_FIXTURE_AUTHORITY"), token,
                integrated ? "integrated" : "fixture");
        var successService = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode), journal, successGate);
        var successPath = new ExperimentalCaptureAttemptAdapter(manager, journal, authority, successService);
        long start = System.nanoTime();
        var committed = successPath.captureAuthenticated(command);
        long elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
        assertThat(elapsed).isLessThan(4250);
        System.out.printf("Capture %s adapter_ms=%d (reply/transport reserve 750 ms)%n",
                integrated ? "integrated" : "fixture", elapsed);
        assertThat(committed.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(committed.path("debitEvidence").asText()).isEqualTo("POSTED");
        Files.writeString(faultMode, "authority-timeout");
        long replayStart = System.nanoTime();
        assertThat(successPath.captureAuthenticated(command)).isEqualTo(committed);
        System.out.printf("Capture replay_ms=%d%n", Duration.ofNanos(System.nanoTime() - replayStart).toMillis());
        Files.writeString(faultMode, "pass");
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(75);
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_ledger", java.util.UUID.class))
                .containsExactly(command.attemptId());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_journal_proof_history", java.util.UUID.class))
                .containsExactly(command.attemptId());
    }

    private static PaymentOrderGateClient measuredGate(String origin, String token, String route) {
        return new PaymentOrderGateClient(origin, token, 500, 1500) {
            @Override
            void requireAccepted(CanonicalCaptureCommand command, UUID invocationId, UUID targetTransactionId,
                    Duration remaining) {
                long start = System.nanoTime();
                try {
                    super.requireAccepted(command, invocationId, targetTransactionId, remaining);
                } finally {
                    System.out.printf("Gate %s elapsed_ms=%d cap_ms=%d%n", route,
                            Duration.ofNanos(System.nanoTime() - start).toMillis(), remaining.toMillis());
                }
            }
        };
    }

    private static void assertRejected(ExperimentalCaptureAttemptAdapter service, CanonicalCaptureCommand command,
            String fault) {
        long start = System.nanoTime();
        assertThatThrownBy(() -> service.captureAuthenticated(command))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.code()).isEqualTo("SERVICE_UNAVAILABLE");
                });
        long elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
        System.out.printf("Capture fault=%s adapter_ms=%d%n", fault, elapsed);
        assertThat(elapsed).as("Capture budget for %s", fault).isLessThan(4250);
    }

    private static void assertRejected(CanonicalCaptureService service, CanonicalCaptureCommand command,
            CanonicalCaptureService.VerifiedAttempt grant, String code) {
        assertThatThrownBy(() -> service.captureWithGate(command, grant))
                .isInstanceOfSatisfying(PaymentException.class, error -> assertThat(error.code()).isEqualTo(code));
    }

    private static void assertRolledBack(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(175);
        for (String table : List.of("payment_obligations", "payment_attempts", "payment_ledger", "operation_journal",
                "payment_journal_proof_history")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing fixture setting " + name);
        return value;
    }
}
