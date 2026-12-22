package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.*;
import com.example.orderworkflow.payment.repository.*;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.example.orderworkflow.payment.service.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

/** API14 6.4 / DB15 14.2: query observes committed domain facts only.
 * Synthetic local grants, no Refund HTTP/Gate/runtime acceptance. */
@Testcontainers
class RefundQueryCommitVisibilityTests {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void queryCannotExposeUncommittedRefundAndRemainsReadOnlyAfterCompletion(boolean rollback) throws Exception {
        String schema = "refund_visibility_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();
        String url = PG.getJdbcUrl() + (PG.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
        var db = new DriverManagerDataSource(url, PG.getUsername(), PG.getPassword());
        var jdbc = new JdbcTemplate(db);
        // Dedicated DataSource and thread: cannot accidentally join the owner's transaction.
        var observer = new JdbcTemplate(new DriverManagerDataSource(url, PG.getUsername(), PG.getPassword()));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);
        tx.executeWithoutResult(s -> mode.cutOverToCanonical());
        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");
        UUID obligation = UUID.randomUUID(), attempt = UUID.randomUUID();
        var capture = new CanonicalCaptureCommand(UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt, "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");
        String payment = tx.execute(s -> {
            var grant = new Invocation(capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);
            String id = effects.prepareCapture(capture, "OWNER-1", capture.payloadHash(), 1, grant);
            assertThat(effects.postCapture("ORDER-1", obligation, "OWNER-1", attempt, grant)).isEqualTo("SUCCEEDED");
            return id;
        });
        var identity = new CanonicalRefundIdentity("ORDER-1", payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());
        var service = new CanonicalRefundService(effects, new RefundQueryRepository(jdbc));
        var query = new RefundQueryRepository(observer);
        var grant = new CanonicalRefundService.VerifiedRefund(obligation, "OWNER-1", identity.payloadHash(),
                new Invocation(identity.commandId(), identity.intentId(), "TX-REFUND", 1));
        var baseline = state(observer);
        var ready = new CompletableFuture<RefundQueryRepository.Snapshot>();
        var release = new CountDownLatch(1);
        var writer = Executors.newSingleThreadExecutor();
        try {
            var done = writer.submit(() -> tx.execute(s -> {
                try {
                    var result = service.refund(identity, grant);
                    ready.complete(result);
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Observer did not release writer");
                    if (rollback) s.setRollbackOnly();
                    return result;
                } catch (Exception failure) {
                    ready.completeExceptionally(failure);
                    throw new IllegalStateException("Refund fixture failed", failure);
                }
            }));
            var pending = ready.get(15, TimeUnit.SECONDS);
            assertMissing(query, pending.refundId(), identity.idempotencyKey());
            assertThat(state(observer)).isEqualTo(baseline); // No balance, credit, refund or journal visible.
            assertThat(done.isDone()).isFalse();
            release.countDown();
            assertThat(done.get(15, TimeUnit.SECONDS)).isEqualTo(pending);
            if (rollback) {
                assertMissing(query, pending.refundId(), identity.idempotencyKey());
                assertThat(state(observer)).isEqualTo(baseline);
            } else {
                var committed = state(observer);
                assertThat(query.findByRefundId(pending.refundId())).isEqualTo(pending);
                assertThat(query.findByKey(identity.idempotencyKey())).isEqualTo(pending);
                assertThat(pending.status()).isEqualTo("SUCCEEDED");
                assertThat(pending.amount()).isEqualTo("100.00");
                assertThat(pending.refundedAt()).isNotNull();
                assertThat(observer.queryForObject("SELECT balance FROM mock_accounts", Integer.class)).isEqualTo(200);
                assertThat(observer.queryForList("SELECT direction FROM payment_ledger", String.class))
                        .containsExactlyInAnyOrder("DEBIT", "CREDIT");
                assertThat(observer.queryForList("SELECT operation FROM operation_journal", String.class))
                        .containsExactlyInAnyOrder("CAPTURE", "REFUND");
                assertThat(state(observer)).isEqualTo(committed); // Both queries have zero writes.
            }
        } finally {
            release.countDown();
            writer.shutdownNow();
            assertThat(writer.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void assertMissing(RefundQueryRepository query, String id, String key) {
        assertThatThrownBy(() -> query.findByRefundId(id)).isInstanceOfSatisfying(PaymentException.class,
                e -> { assertThat(e.status()).isEqualTo(404); assertThat(e.code()).isEqualTo("REFUND_NOT_FOUND"); });
        assertThatThrownBy(() -> query.findByKey(key)).isInstanceOfSatisfying(PaymentException.class,
                e -> { assertThat(e.status()).isEqualTo(404); assertThat(e.code()).isEqualTo("REFUND_NOT_FOUND"); });
    }

    private static List<List<String>> state(JdbcTemplate jdbc) {
        return List.of("mock_accounts", "payment_obligations", "payment_attempts", "refund_obligations",
                "payment_ledger", "operation_journal").stream().map(table ->
                jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY 1", String.class)).toList();
    }
}
