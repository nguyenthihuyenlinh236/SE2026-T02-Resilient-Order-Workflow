package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.example.orderworkflow.payment.repository.RefundQueryRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.CanonicalRefundService;
import com.example.orderworkflow.payment.service.CanonicalRefundService.VerifiedRefund;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Local PG commitments only. No Order grant, HTTP dispatch or evidence delivery. */
@Testcontainers
class PaymentClosurePrimitiveIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String OWNER = "OWNER-1";
    private static final String ORDER = "ORDER-1";
    private final UUID obligation = UUID.randomUUID();
    private final CanonicalCaptureCommand first = command("a");
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private PaymentEffectRepository effects;
    private RefundReplayRepository replay;

    @BeforeEach
    void isolatedPaymentSchema() {
        String schema = "closure_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();
        String url = POSTGRES.getJdbcUrl();
        var db = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        tx.executeWithoutResult(s -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', ?, 'VND', 200, 0)", OWNER);
        effects = new PaymentEffectRepository(jdbc, mode);
        replay = new RefundReplayRepository(jdbc, json);
    }

    private CanonicalCaptureCommand command(String fixtureHash) {
        UUID attempt = UUID.randomUUID();
        return new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, fixtureHash.repeat(64), ORDER, obligation, attempt, OWNER, "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
    }

    private Invocation fixtureInvocation(CanonicalCaptureCommand c) {
        return new Invocation(c.commandId(), c.intentId(), UUID.randomUUID().toString(), c.generation());
    }

    private String capture(CanonicalCaptureCommand c, int ordinal, String expected) {
        var grant = fixtureInvocation(c);
        String payment = effects.prepareCapture(c, OWNER, c.payloadHash(), ordinal, grant);
        assertThat(effects.postCapture(ORDER, obligation, OWNER, c.attemptId(), grant)).isEqualTo(expected);
        effects.saveCaptureProof(c, grant);
        return payment;
    }

    private void lockClosure() {
        effects.lockClosureScope(ORDER, obligation, OWNER, first.attemptId());
    }

    // Disposition supplied explicitly by the fixture, never derived from a missing row or lock wait.
    private void record(String disposition, String effect) {
        jdbc.update("""
                INSERT INTO closure_journal (closure_id,idempotency_key,obligation_id,operation,attempt_id,
                    command_id,request_hash,status,effect_id,closed_at)
                VALUES ('C1',?,?,'CAPTURE',?,?,repeat('c',64),?,?,
                    CASE WHEN ? = 'EFFECT_UNRESOLVED' THEN NULL ELSE clock_timestamp() END)
                """, "closure:payment-service:CAPTURE:" + first.commandId() + ":" + first.attemptId() + ":v1",
                obligation, first.attemptId(), first.commandId(), disposition, effect, disposition);
        if ("NO_EFFECT".equals(disposition)) {
            jdbc.update("""
                    INSERT INTO closure_tombstones (closure_id,obligation_id,operation,attempt_id,command_id,
                        request_hash,closed_generation,no_effect_at)
                    SELECT closure_id,obligation_id,operation,attempt_id,command_id,request_hash,1,closed_at
                    FROM closure_journal WHERE closure_id='C1'
                    """);
        }
    }

    private List<String> financialState() {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM mock_accounts t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_obligations t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_attempts t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_ledger t UNION ALL
                SELECT to_jsonb(t)::text FROM refund_obligations t UNION ALL
                SELECT to_jsonb(t)::text FROM operation_journal t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_journal_proof_history t UNION ALL
                SELECT to_jsonb(t)::text FROM payment_evidence_delivery t ORDER BY 1
                """, String.class);
    }

    private void race(Runnable winner, Runnable contender) throws Exception {
        var pid = new CompletableFuture<Integer>();
        var worker = Executors.newSingleThreadExecutor();
        try {
            var pending = tx.execute(s -> {
                winner.run();
                var future = worker.submit(() -> tx.executeWithoutResult(other -> {
                    pid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    contender.run();
                }));
                int blocked = pid.orTimeout(10, TimeUnit.SECONDS).join();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!jdbc.queryForObject("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))",
                        Boolean.class, blocked)) {
                    if (future.isDone() || System.nanoTime() >= deadline) fail("Expected PostgreSQL lock contention");
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                return future;
            });
            pending.get(15, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void closureWinsBeforeObligationAndLateCaptureCannotHydrateGuard() throws Exception {
        race(() -> {
            lockClosure();
            record("NO_EFFECT", null);
        }, () -> assertThatThrownBy(() -> capture(first, 1, "SUCCEEDED"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed for this generation"));
        assertThat(jdbc.queryForObject("""
                SELECT status='GUARD_ONLY' AND account_id IS NULL AND amount IS NULL AND currency IS NULL
                    AND successful_attempt_id IS NULL FROM payment_obligations
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM closure_tombstones JOIN closure_journal USING (closure_id)
                WHERE status='NO_EFFECT' AND closed_generation=1
                """, Integer.class)).isOne();
        assertThat(financialState()).hasSize(2); // only the original account and guard
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(200);
    }

    @Test
    void committedCaptureWinsAndClosureFindsTheMatchingEffect() throws Exception {
        race(() -> capture(first, 1, "SUCCEEDED"), () -> {
            lockClosure();
            var before = financialState();
            String effect = jdbc.queryForObject("""
                    SELECT j.response_snapshot->>'paymentId'
                    FROM operation_journal j JOIN payment_journal_proof_history p USING (journal_id)
                    WHERE j.operation='CAPTURE' AND j.final_status='SUCCEEDED' AND j.request_hash=?
                      AND j.command_id=? AND j.intent_id=? AND p.attempt_id=? AND j.idempotency_key=?
                    """, String.class, first.payloadHash(), first.commandId(), first.intentId(),
                    first.attemptId(), first.idempotencyKey());
            record("EFFECT_FOUND", effect);
            assertThat(financialState()).isEqualTo(before);
        });
        assertThat(jdbc.queryForObject("""
                SELECT c.status='EFFECT_FOUND' AND c.effect_id=a.payment_id
                FROM closure_journal c JOIN payment_attempts a USING (attempt_id)
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(100);
        assertThat(jdbc.queryForList("SELECT * FROM closure_tombstones")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "IN_PROGRESS"})
    void durableNonFinalAttemptIsNotNoEffect(String state) {
        tx.executeWithoutResult(s -> {
            effects.prepareCapture(first, OWNER, first.payloadHash(), 1, fixtureInvocation(first));
            jdbc.update("UPDATE payment_attempts SET status=? WHERE attempt_id=?", state, first.attemptId());
        });
        var before = financialState();
        tx.executeWithoutResult(s -> {
            lockClosure();
            assertThat(jdbc.queryForObject("SELECT status FROM payment_attempts WHERE attempt_id=?",
                    String.class, first.attemptId())).isEqualTo(state);
            record("EFFECT_UNRESOLVED", null);
        });
        assertThat(financialState()).isEqualTo(before);
        assertThat(jdbc.queryForObject("""
                SELECT status='EFFECT_UNRESOLVED' AND effect_id IS NULL AND closed_at IS NULL FROM closure_journal
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForList("SELECT * FROM closure_tombstones")).isEmpty();
    }

    @Test
    void rollbackAfterFenceDoesNotLeakGuardJournalOrTombstone() {
        var before = financialState();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            lockClosure();
            record("NO_EFFECT", null);
            throw new IllegalStateException("fixture rollback");
        })).hasMessage("fixture rollback");
        assertThat(financialState()).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM closure_journal")).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM closure_tombstones")).isEmpty();
    }

    @Test
    void historicalClosureReadAfterSuccessfulRetryPreservesSecondAttemptAndProof() {
        jdbc.update("UPDATE mock_accounts SET balance=50");
        tx.executeWithoutResult(s -> capture(first, 1, "FAILED"));
        tx.executeWithoutResult(s -> {
            lockClosure();
            assertThat(jdbc.queryForObject("SELECT debit_evidence FROM payment_attempts", String.class))
                    .isEqualTo("NO_DEBIT");
            record("NO_EFFECT", null);
        });
        String historical = history();
        jdbc.update("UPDATE mock_accounts SET balance=200");
        var second = command("b");
        tx.executeWithoutResult(s -> capture(second, 2, "SUCCEEDED"));
        var before = financialState();
        assertThat(history()).isEqualTo(historical);
        assertThat(jdbc.queryForObject("SELECT successful_attempt_id FROM payment_obligations", UUID.class))
                .isEqualTo(second.attemptId());
        assertThat(jdbc.queryForObject("SELECT attempt_id FROM payment_ledger", UUID.class)).isEqualTo(second.attemptId());
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_journal_proof_history", UUID.class))
                .containsExactlyInAnyOrder(first.attemptId(), second.attemptId());
        assertThat(financialState()).isEqualTo(before);
    }

    private String history() {
        return jdbc.queryForObject("""
                SELECT jsonb_build_array(to_jsonb(j),to_jsonb(t))::text
                FROM closure_journal j JOIN closure_tombstones t USING (closure_id)
                WHERE j.attempt_id=? AND j.command_id=? AND j.obligation_id=?
                """, String.class, first.attemptId(), first.commandId(), obligation);
    }

    private CanonicalRefundIdentity refundIdentity() {
        String payment = tx.execute(s -> capture(first, 1, "SUCCEEDED"));
        return new CanonicalRefundIdentity(ORDER, payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newerFixtureGrantCannotOverrideRefundBinding(boolean alreadyCredited) {
        var id = refundIdentity();
        var service = new CanonicalRefundService(effects, new RefundQueryRepository(jdbc));
        if (alreadyCredited) {
            var original = new VerifiedRefund(obligation, OWNER, id.payloadHash(),
                    new Invocation(id.commandId(), id.intentId(), "TX-ORIGINAL", 2));
            tx.executeWithoutResult(s -> service.refund(id, original));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_ledger WHERE direction='CREDIT'", Integer.class))
                .isEqualTo(alreadyCredited ? 1 : 0);
        var before = financialState();
        // Keep the request fixed and vary exactly one binding field in each fixture grant.
        for (var grant : List.of(
                new VerifiedRefund(obligation, OWNER, id.payloadHash(),
                        new Invocation(first.commandId(), id.intentId(), "TX-COMMAND", 3)),
                new VerifiedRefund(obligation, OWNER, id.payloadHash(),
                        new Invocation(id.commandId(), first.intentId(), "TX-INTENT", 3)),
                new VerifiedRefund(obligation, OWNER, first.payloadHash(),
                        new Invocation(id.commandId(), id.intentId(), "TX-HASH", 3)))) {
            assertThatThrownBy(() -> tx.execute(s -> service.refund(id, grant)))
                    .as(grant.invocation().targetTransactionId())
                    .isInstanceOfSatisfying(PaymentException.class, error -> {
                        assertThat(error.status()).isEqualTo(409);
                        assertThat(error.code()).isEqualTo("GATE_DENIED");
                    });
            assertThat(financialState()).isEqualTo(before);
        }
    }

    @Test
    void olderGenerationReplayPreservesWinningRefundTransaction() {
        var id = refundIdentity();
        var service = new CanonicalRefundService(effects, new RefundQueryRepository(jdbc));
        var winner = new VerifiedRefund(obligation, OWNER, id.payloadHash(),
                new Invocation(id.commandId(), id.intentId(), "TX-WINNER", 2));
        var result = tx.execute(s -> service.refund(id, winner));
        assertThat(result.status()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT target_transaction_id FROM operation_journal WHERE operation='REFUND'",
                String.class)).containsExactly("TX-WINNER");
        var committed = financialState();

        // Historical read only. This does not authorize a stale worker to dispatch a new effect.
        var late = new VerifiedRefund(obligation, OWNER, id.payloadHash(),
                new Invocation(id.commandId(), id.intentId(), "TX-LATE", 1));
        var historical = tx.execute(s -> service.refund(id, late));
        assertThat(historical).isEqualTo(result);
        assertThat(financialState()).isEqualTo(committed);
    }

    @Test
    void refundReplayRequiresExactCanonicalJournalAndSuccessfulAttemptBinding() throws Exception {
        var id = refundIdentity();
        tx.executeWithoutResult(s -> {
            var refund = effects.prepareRefund(id, obligation, OWNER);
            effects.postRefund(ORDER, obligation, OWNER, refund.refundId(),
                    new Invocation(id.commandId(), id.intentId(), "TX-REFUND", 1));
        });
        var expected = json.readTree(jdbc.queryForObject("""
                SELECT response_snapshot::text FROM operation_journal WHERE operation='REFUND'
                """, String.class));
        var before = financialState();
        assertThat(replay.findExactFinal(id, OWNER, obligation, first.attemptId())).isEqualTo(expected);
        assertRejected(id, "OTHER", obligation, first.attemptId());
        assertRejected(id, OWNER, UUID.randomUUID(), first.attemptId());
        assertRejected(id, OWNER, obligation, UUID.randomUUID());
        assertRejected(new CanonicalRefundIdentity(ORDER, id.paymentId(), id.reason(), id.intentId(),
                UUID.randomUUID()), OWNER, obligation, first.attemptId());
        assertRejected(new CanonicalRefundIdentity(ORDER, id.paymentId(), id.reason(), UUID.randomUUID(),
                id.commandId()), OWNER, obligation, first.attemptId());
        assertRejected(new CanonicalRefundIdentity(ORDER, id.paymentId(), CanonicalRefundIdentity.Reason.ORDER_EXPIRED,
                id.intentId(), id.commandId()), OWNER, obligation, first.attemptId());
        assertThat(financialState()).isEqualTo(before);
    }

    @Test
    void failedRefundWithoutCanonicalJournalCannotSupplyHistoricalReplay() {
        var id = refundIdentity();
        tx.executeWithoutResult(s -> {
            effects.prepareRefund(id, obligation, OWNER);
            jdbc.update("""
                    UPDATE refund_obligations SET status='FAILED', reason_code='FIXTURE_FAILURE',
                        manual_intervention=true, completed_at=clock_timestamp()
                    """);
        });
        var before = financialState();
        assertRejected(id, OWNER, obligation, first.attemptId());
        assertThat(financialState()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedFinalSnapshotNeedsProvenCommandBindingEvenWithMatchingJournal(boolean bound) {
        var id = refundIdentity();
        // Synthetic terminal failure for replay only. There is no live failure writer in this slice.
        jdbc.update("""
                INSERT INTO refund_obligations (refund_id, obligation_id, successful_attempt_id, idempotency_key,
                    payload_hash, hash_schema_version, reason, amount, currency, command_id, intent_id,
                    status, completed_at, manual_intervention, reason_code)
                SELECT 'REF-1', obligation_id, successful_attempt_id, ?, ?, 'canonical-v1', 'ORDER_FAILED',
                    amount, currency, ?::uuid, ?::uuid, 'FAILED', clock_timestamp(), TRUE, 'FIXTURE_FAILURE'
                FROM payment_obligations
                """, id.idempotencyKey(), id.payloadHash(), bound ? id.commandId() : null, bound ? id.intentId() : null);
        jdbc.update("""
                INSERT INTO operation_journal (owner_service, operation, command_id, intent_id, target_transaction_id,
                    idempotency_key, request_hash, hash_schema_version, response_snapshot, final_status)
                SELECT 'payment-service', 'REFUND', ?, ?, 'TX-FAILED', idempotency_key, payload_hash, 'canonical-v1',
                    jsonb_build_object('refundId', refund_id, 'paymentId', ?::text, 'orderId', 'ORDER-1',
                        'status', status, 'idempotencyKey', idempotency_key, 'reason', reason, 'amount', amount::text,
                        'currency', currency, 'createdAt', to_char(created_at AT TIME ZONE 'UTC',
                        'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'), 'refundedAt', NULL), status
                FROM refund_obligations
                """, id.commandId(), id.intentId(), id.paymentId());
        var before = financialState();
        if (bound) {
            var saved = replay.findExactFinal(id, OWNER, obligation, first.attemptId());
            assertThat(saved.path("status").asText()).isEqualTo("FAILED");
            assertThat(saved.path("refundedAt").isNull()).isTrue();
        } else {
            assertRejected(id, OWNER, obligation, first.attemptId());
        }
        assertThat(financialState()).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT direction FROM payment_ledger", String.class)).containsExactly("DEBIT");
    }

    private void assertRejected(CanonicalRefundIdentity id, String owner, UUID boundObligation, UUID attempt) {
        assertThatThrownBy(() -> replay.findExactFinal(id, owner, boundObligation, attempt))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(409));
    }
}
