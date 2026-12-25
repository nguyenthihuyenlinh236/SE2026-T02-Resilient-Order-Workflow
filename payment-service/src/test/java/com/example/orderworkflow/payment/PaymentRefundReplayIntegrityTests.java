package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Local repository grants only. No live Refund authority or HTTP dispatch. */
@Testcontainers
class PaymentRefundReplayIntegrityTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @ParameterizedTest
    @ValueSource(strings = {"valid", "amount", "paymentId", "currency", "missing", "extra"})
    void exactBindingCannotAuthorizeADifferentSnapshot(String scenario) throws Exception {
        String schema = "refund_" + UUID.randomUUID().toString().replace("-", "");
        String url = POSTGRES.getJdbcUrl();
        Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();
        var db = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);
        tx.executeWithoutResult(s -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        var capture = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
        String payment = tx.execute(s -> {
            var grant = new Invocation(capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);
            String id = effects.prepareCapture(capture, "OWNER-1", capture.payloadHash(), 1, grant);
            assertThat(effects.postCapture("ORDER-1", obligation, "OWNER-1", attempt, grant)).isEqualTo("SUCCEEDED");
            effects.saveCaptureProof(capture, grant);
            return id;
        });
        var refund = new CanonicalRefundIdentity("ORDER-1", payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());
        // Alter only the incoming JSON before its first insert. Never update append-only history.
        jdbc.execute("""
                CREATE FUNCTION fixture_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    NEW.response_snapshot := CASE current_setting('fixture.scenario')
                        WHEN 'amount' THEN NEW.response_snapshot || '{"amount":"99.00"}'::jsonb
                        WHEN 'paymentId' THEN NEW.response_snapshot || '{"paymentId":"OTHER"}'::jsonb
                        WHEN 'currency' THEN NEW.response_snapshot || '{"currency":"USD"}'::jsonb
                        WHEN 'missing' THEN NEW.response_snapshot - 'reason'
                        WHEN 'extra' THEN NEW.response_snapshot || '{"extra":null}'::jsonb
                        ELSE NEW.response_snapshot END;
                    RETURN NEW;
                END; $$;
                """);
        jdbc.execute("""
                CREATE TRIGGER fixture_snapshot BEFORE INSERT ON operation_journal
                FOR EACH ROW WHEN (NEW.operation = 'REFUND') EXECUTE FUNCTION fixture_snapshot()
                """);
        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("SELECT set_config('fixture.scenario', ?, true)", String.class, scenario);
            var prepared = effects.prepareRefund(refund, obligation, "OWNER-1");
            effects.postRefund("ORDER-1", obligation, "OWNER-1", prepared.refundId(),
                    new Invocation(refund.commandId(), refund.intentId(), "TX-REFUND", 1));
        });
        var json = new ObjectMapper();
        var saved = json.readTree(jdbc.queryForObject("""
                SELECT response_snapshot::text FROM operation_journal WHERE operation='REFUND'
                    AND command_id=? AND intent_id=? AND idempotency_key=? AND request_hash=?
                    AND final_status='SUCCEEDED'
                """, String.class, refund.commandId(), refund.intentId(), refund.idempotencyKey(), refund.payloadHash()));
        switch (scenario) {
            case "amount" -> assertThat(saved.path("amount").asText()).isEqualTo("99.00");
            case "paymentId" -> assertThat(saved.path("paymentId").asText()).isEqualTo("OTHER");
            case "currency" -> assertThat(saved.path("currency").asText()).isEqualTo("USD");
            case "missing" -> assertThat(saved.has("reason")).isFalse();
            case "extra" -> assertThat(saved.has("extra")).isTrue();
            case "valid" -> assertThat(saved.path("paymentId").asText()).isEqualTo(payment);
            default -> throw new AssertionError(scenario);
        }
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");
        var before = state(jdbc);
        var replay = new RefundReplayRepository(jdbc, json);
        if ("valid".equals(scenario)) {
            assertThat(replay.findExactFinal(refund, "OWNER-1", obligation, attempt)).isEqualTo(saved);
        } else {
            assertThatThrownBy(() -> replay.findExactFinal(refund, "OWNER-1", obligation, attempt))
                    .isInstanceOfSatisfying(PaymentException.class, error -> {
                        assertThat(error.status()).isEqualTo(409);
                        assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                    });
        }
        assertThat(state(jdbc)).isEqualTo(before);
    }

    @org.junit.jupiter.api.Test
    void refundProofSharesSuccessfulCaptureAttemptVersionSpace() {
        String schema = "refund_proof_" + UUID.randomUUID().toString().replace("-", "");
        String url = POSTGRES.getJdbcUrl();

        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();

        var db = new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());

        var jdbc = new JdbcTemplate(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);

        tx.executeWithoutResult(s -> mode.cutOverToCanonical());

        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");

        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();

        var capture = new CanonicalCaptureCommand(
                UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt,
                "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");

        String payment = tx.execute(s -> {
            var grant = new Invocation(
                    capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);

            String id = effects.prepareCapture(
                    capture, "OWNER-1", capture.payloadHash(), 1, grant);

            assertThat(effects.postCapture(
                    "ORDER-1", obligation, "OWNER-1", attempt, grant))
                    .isEqualTo("SUCCEEDED");

            effects.saveCaptureProof(capture, grant);
            return id;
        });

        var captureBefore = jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'");

        var refund = new CanonicalRefundIdentity(
                "ORDER-1", payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());

        tx.executeWithoutResult(s -> {
            var prepared = effects.prepareRefund(refund, obligation, "OWNER-1");
            assertThat(prepared.replay()).isFalse();

            effects.postRefund("ORDER-1", obligation, "OWNER-1",
                    prepared.refundId(),
                    new Invocation(refund.commandId(), refund.intentId(), "TX-REFUND", 1));
        });

        // Schema-only fixture: not a canonical Evidence hash or runtime proof writer.
        String insertProof = """
                INSERT INTO payment_journal_proof_history
                    (journal_id, intent_id, command_id, operation, attempt_id,
                     resource_version, evidence_id, observed_at, evidence_hash, result)
                SELECT journal_id, intent_id, command_id, operation, ?, ?, ?,
                    completed_at, ?,
                    jsonb_build_object(
                        'refundId', response_snapshot->'refundId',
                        'paymentId', response_snapshot->'paymentId')
                FROM operation_journal
                WHERE operation='REFUND' AND intent_id=? AND command_id=?
                """;

        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                jdbc.update(insertProof, attempt, 1, UUID.randomUUID().toString(),
                        "b".repeat(64), refund.intentId(), refund.commandId())))
                .rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
                        error -> assertThat(error.getSQLState()).isEqualTo("23505"));

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_journal_proof_history WHERE operation='REFUND'",
                Integer.class)).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_proof_versions", Integer.class)).isOne();

        tx.executeWithoutResult(s -> assertThat(
                jdbc.update(insertProof, attempt, 2, UUID.randomUUID().toString(),
                        "b".repeat(64), refund.intentId(), refund.commandId()))
                .isOne());

        assertThat(jdbc.queryForList("""
                SELECT resource_version::text FROM payment_proof_versions
                WHERE attempt_id=? ORDER BY resource_version
                """, String.class, attempt)).containsExactly("1", "2");

        assertThat(jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'"))
                .isEqualTo(captureBefore);

        assertThat(jdbc.queryForList(
                "SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");

        assertThat(jdbc.queryForObject(
                "SELECT balance FROM mock_accounts WHERE account_id='ACCT-1'",
                java.math.BigDecimal.class)).isEqualByComparingTo("200.00");
    }

    private static List<String> state(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM mock_accounts t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_obligations t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_attempts t UNION ALL
                SELECT to_jsonb(t)::text FROM refund_obligations t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_ledger t UNION ALL
                SELECT to_jsonb(t)::text FROM operation_journal t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_journal_proof_history t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_evidence_delivery t ORDER BY 1
                """, String.class);
    }
}
