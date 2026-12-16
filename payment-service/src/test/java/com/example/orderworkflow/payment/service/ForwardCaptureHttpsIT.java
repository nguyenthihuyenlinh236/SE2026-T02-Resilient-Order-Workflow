package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
        var gate = new PaymentOrderGateClient(env("PAYMENT_FIXTURE_GATE"), token, 500, 1500);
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
        var successGate = new PaymentOrderGateClient(integrated ? realGate : env("PAYMENT_FIXTURE_AUTHORITY"),
                token, 500, 1500);
        var successService = new CanonicalCaptureService(new PaymentEffectRepository(jdbc, mode), journal, successGate);
        var successPath = new ExperimentalCaptureAttemptAdapter(manager, journal, authority, successService);
        System.out.println("Capture budget scope: Gate connect cap_ms=500 included in Gate cap_ms=1500; "
                + "reply/transport cap_ms=750 status=NOT_VERIFIED (Capture HTTP remains replay-only)");
        var success = new CaptureTimings(integrated ? "integrated-success" : "fixture-success");
        var committed = success.capture(successPath, command);
        success.report();
        success.assertCompletedPhases(CaptureAttemptBudget.Phase.values());
        assertThat(committed.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(committed.path("debitEvidence").asText()).isEqualTo("POSTED");
        Files.writeString(faultMode, "authority-timeout");
        var replay = new CaptureTimings("exact-replay");
        assertThat(replay.capture(successPath, command)).isEqualTo(committed);
        replay.report();
        replay.assertCompletedPhases(CaptureAttemptBudget.Phase.REPLAY);
        Files.writeString(faultMode, "pass");
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(75);
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_ledger", java.util.UUID.class))
                .containsExactly(command.attemptId());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM operation_journal", Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_journal_proof_history", java.util.UUID.class))
                .containsExactly(command.attemptId());
    }

    private static final class CaptureTimings {
        private final String scenario;
        private final List<CaptureAttemptBudget.Timing> phases = new ArrayList<>();
        private long elapsed;

        CaptureTimings(String scenario) {
            this.scenario = scenario;
        }

        JsonNode capture(ExperimentalCaptureAttemptAdapter service, CanonicalCaptureCommand command) {
            long started = System.nanoTime();
            try {
                return service.captureAuthenticated(command, phases::add);
            } finally {
                elapsed = System.nanoTime() - started;
            }
        }

        void report() {
            long limit = Duration.ofMillis(CaptureAttemptBudget.ADAPTER_LIMIT_MS).toNanos();
            for (var sample : phases) {
                System.out.printf(Locale.ROOT,
                        "Capture scenario=%s phase=%s cap_ms=%d effective_ms=%.3f actual_ms=%.3f remaining_ms=%.3f%n",
                        scenario, sample.phase(), sample.phase().capMillis, millis(sample.limitNanos()),
                        millis(sample.elapsedNanos()), millis(sample.remainingNanos()));
            }
            System.out.printf(Locale.ROOT, "Capture scenario=%s adapter cap_ms=%d actual_ms=%.3f remaining_ms=%.3f%n",
                    scenario, CaptureAttemptBudget.ADAPTER_LIMIT_MS, millis(elapsed), millis(limit - elapsed));
            assertThat(elapsed).as("Adapter budget for %s", scenario).isLessThanOrEqualTo(limit);
        }

        void assertCompletedPhases(CaptureAttemptBudget.Phase... expected) {
            assertThat(phases).extracting(CaptureAttemptBudget.Timing::phase).containsExactly(expected);
            assertThat(phases).allSatisfy(sample -> assertThat(sample.remainingNanos())
                    .as("Remaining time for %s in %s", sample.phase(), scenario).isPositive());
        }

        private static double millis(long nanos) {
            return nanos / 1_000_000.0;
        }
    }

    private static void assertRejected(ExperimentalCaptureAttemptAdapter service, CanonicalCaptureCommand command,
            String fault) {
        var timings = new CaptureTimings(fault);
        assertThatThrownBy(() -> timings.capture(service, command))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.code()).isEqualTo("SERVICE_UNAVAILABLE");
                });
        timings.report();
        if (fault.startsWith("gate-")) {
            assertThat(timings.phases).extracting(CaptureAttemptBudget.Timing::phase).containsExactly(
                    CaptureAttemptBudget.Phase.REPLAY, CaptureAttemptBudget.Phase.AUTHORITY,
                    CaptureAttemptBudget.Phase.POOL_LOCK, CaptureAttemptBudget.Phase.GATE);
        } else {
            assertThat(timings.phases).extracting(CaptureAttemptBudget.Timing::phase).containsExactly(
                    CaptureAttemptBudget.Phase.REPLAY, CaptureAttemptBudget.Phase.AUTHORITY);
        }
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
