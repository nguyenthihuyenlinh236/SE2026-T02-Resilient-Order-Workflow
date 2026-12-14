package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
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
