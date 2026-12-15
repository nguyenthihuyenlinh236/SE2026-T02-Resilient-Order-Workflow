package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.repository.OrderStateRepository.CompensationMaterialization;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class CompensationIntentCoordinatorIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String HASH = "a".repeat(64);
    private static final BigDecimal TOTAL = new BigDecimal("100.00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OrderStateMachine machine;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired CompensationIntentCoordinator coordinator;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;

    @ParameterizedTest
    @ValueSource(strings = {"CANCEL", "RELEASE", "UNDO_COMMIT", "REFUND"})
    void createsExactlyOneBoundUndispatchedIntentUsingApi14Preimage(String operation) throws Exception {
        var f = order();
        var claim = expiry(f);
        UUID attempt = null;
        switch (operation) {
            case "CANCEL" -> intent(f, "RESERVE", f.reservation(), null, null, true);
            case "RELEASE" -> {
                reservation(f, "RESERVED");
                var reserve = intent(f, "RESERVE", f.reservation(), null, null, true);
                proof(f, reserve, f.reservation(), f.reservation(), "RESERVED", "{}", null, null, HASH);
            }
            case "UNDO_COMMIT" -> {
                reservation(f, "COMMITTED");
                var commit = intent(f, "COMMIT", f.reservation(), "commit-1", null, true);
                proof(f, commit, f.reservation(), f.reservation(), "COMMITTED",
                        "{\"commitId\":\"commit-1\"}", null, null, HASH);
            }
            case "REFUND" -> attempt = captured(f, null);
            default -> throw new AssertionError(operation);
        }

        var result = materialize(f, claim);
        assertThat(result.decision().action().name()).isEqualTo(operation);
        Intent created = result.createdIntent();
        assertThat(created).isNotNull();
        var payload = json.readTree(created.payload());
        String expectedPreimage = switch (operation) {
            case "CANCEL" -> "[\"CANCEL\",\"%s\",\"ORDER_EXPIRED\",\"%s\",\"%s\"]"
                    .formatted(f.order(), created.id(), created.commandId());
            case "RELEASE" -> "[\"RELEASE\",\"%s\",\"%s\",\"%s\",\"%s\"]"
                    .formatted(f.order(), f.reservation(), created.id(), created.commandId());
            case "UNDO_COMMIT" -> ("{\"commitId\":\"commit-1\",\"intentId\":\"%s\",\"operation\":\"UNDO_COMMIT\","
                    + "\"orderId\":\"%s\",\"reason\":\"ORDER_EXPIRED\",\"reservationId\":\"%s\",\"undoId\":\"%s\"}")
                    .formatted(created.id(), f.order(), f.reservation(), payload.path("undoId").asText());
            case "REFUND" -> ("{\"commandId\":\"%s\",\"intentId\":\"%s\",\"operation\":\"REFUND\","
                    + "\"orderId\":\"%s\",\"paymentId\":\"%s\",\"reason\":\"ORDER_EXPIRED\"}")
                    .formatted(created.commandId(), created.id(), f.order(), payment(f));
            default -> throw new AssertionError(operation);
        };
        assertThat(created.hash()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(expectedPreimage.getBytes(StandardCharsets.UTF_8))));
        assertThat(payload.has("attemptId") || payload.has("amount") || payload.has("claimToken")).isFalse();
        if ("UNDO_COMMIT".equals(operation)) assertThat(payload.path("undoId").asText()).isNotBlank();

        String expectedKey = switch (operation) {
            case "CANCEL" -> "inventory:cancel:" + f.order() + ":v1";
            case "RELEASE" -> "inventory:release:" + f.order() + ":" + f.reservation() + ":v1";
            case "UNDO_COMMIT" -> "inventory:undo-commit:" + f.order() + ":" + f.reservation() + ":commit-1:v1";
            case "REFUND" -> "payment:refund:" + f.order() + ":" + payment(f) + ":v1";
            default -> throw new AssertionError(operation);
        };
        assertThat(created.key()).isEqualTo(expectedKey);
        var stored = jdbc.queryForMap("""
                SELECT i.command_id,i.idempotency_key,i.payload_hash,i.status,i.payment_attempt_id,
                    i.dispatch_authorized_at,st.status step_status
                FROM saga_intents i JOIN saga_steps st USING(intent_id) WHERE i.intent_id=?
                """, created.id());
        assertThat(stored).containsEntry("command_id", created.commandId()).containsEntry("idempotency_key", expectedKey)
                .containsEntry("payload_hash", created.hash()).containsEntry("status", "AUTHORIZED")
                .containsEntry("step_status", "NOT_STARTED").containsEntry("dispatch_authorized_at", null)
                .containsEntry("payment_attempt_id", attempt);
        assertThat(durableCounts(f)).containsEntry("steps", 1L).containsEntry("obligations", 1L).containsEntry("outbox", 0L);
        assertThat(persistence.findOpenObligations(f.order())).singleElement().satisfies(o -> {
            assertThat(o.entityId()).isEqualTo(result.decision().resourceId());
            assertThat(o.ownerService()).isEqualTo("REFUND".equals(operation) ? "payment-service" : "inventory-service");
        });

        var before = durableCounts(f);
        assertThat(materialize(f, claim).createdIntent()).isNull();
        expireLease(f);
        var current = persistence.takeoverExpiredLease(f.order(), claim.generation(), Duration.ofSeconds(30)).orElseThrow();
        assertThat(materialize(f, claim).decision().reason()).isEqualTo("NO_CURRENT_CLAIM");
        var replay = materialize(f, current);
        assertThat(replay.createdIntent()).isNull();
        assertThat(replay.decision().existingIntent().hash()).isEqualTo(created.hash());
        assertThat(replay.decision().existingIntent().commandId()).isEqualTo(created.commandId());
        assertThat(replay.decision().existingIntent().key()).isEqualTo(created.key());
        assertThat(durableCounts(f)).isEqualTo(before);
        assertThat(json.readTree(jdbc.queryForObject("SELECT request_payload::text FROM saga_intents WHERE intent_id=?",
                String.class, created.id()))).isEqualTo(payload);
    }

    @Test
    void concurrentCallersMaterializeOneIntentAndReuseExactOpenObligation() throws Exception {
        var f = order();
        var claim = expiry(f);
        intent(f, "RESERVE", f.reservation(), null, null, true);
        var obligation = new SagaPersistenceRepository.Obligation(UUID.randomUUID(), "INVENTORY_CANCEL",
                "inventory-service", f.order());
        assertThat(persistence.openObligation(f.order(), claim.token(), claim.generation(), obligation)).isTrue();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<CompensationMaterialization> run = () -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("Callers did not start");
                return materialize(f, claim);
            };
            var a = pool.submit(run);
            var b = pool.submit(run);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var results = java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertThat(results).filteredOn(r -> r.createdIntent() != null).hasSize(1);
            assertThat(results).filteredOn(r -> r.createdIntent() == null).singleElement()
                    .satisfies(r -> assertThat(r.decision().reason()).isEqualTo("INVENTORY_INTENT_EXISTS"));
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
        assertThat(persistence.findOpenObligations(f.order())).containsExactly(obligation);
        assertThat(durableCounts(f)).containsEntry("intents", 2L).containsEntry("steps", 1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"saga_obligations", "saga_intents", "saga_steps"})
    void writeFailureRollsBackAllMaterializationRows(String table) {
        var f = order();
        var claim = expiry(f);
        intent(f, "RESERVE", f.reservation(), null, null, true);
        var before = durableCounts(f);
        jdbc.execute("ALTER TABLE " + table + " ADD CONSTRAINT test_reject_compensation CHECK (false) NOT VALID");
        try {
            assertThatThrownBy(() -> materialize(f, claim)).hasStackTraceContaining("test_reject_compensation");
            assertThat(durableCounts(f)).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT test_reject_compensation");
        }
        assertThat(materialize(f, claim).createdIntent()).isNotNull();
    }

    @Test
    void ambiguousRefundProofRollsBackIntentStepAndObligation() {
        var f = order();
        var claim = expiry(f);
        UUID attempt = captured(f, null);
        var capture = jdbc.queryForObject("""
                SELECT intent_id,command_id,idempotency_key FROM payment_attempts WHERE attempt_id=?
                """, (rs, row) -> new StoredIntent(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                "CAPTURE", rs.getString(3)), attempt);
        proof(f, capture, payment(f), attempt.toString(), "SUCCEEDED",
                "{\"paymentId\":\"%s\",\"debitEvidence\":\"POSTED\"}".formatted(payment(f)), attempt, TOTAL, HASH);
        var before = durableCounts(f);
        assertThatThrownBy(() -> materialize(f, claim)).hasStackTraceContaining("exactly one verified successful Capture Attempt");
        assertThat(durableCounts(f)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "IN_PROGRESS"})
    void unverifiedOrInFlightCaptureDoesNotMaterialize(String status) {
        var f = order();
        var claim = expiry(f);
        intent(f, "RESERVE", f.reservation(), null, null, true);
        jdbc.update("UPDATE orders SET capture_status=? WHERE order_id=?", status, f.order());
        var before = durableCounts(f);
        assertThat(materialize(f, claim).decision().reason()).isEqualTo("CAPTURE_UNRESOLVED");
        assertThat(durableCounts(f)).isEqualTo(before);
    }

    @Test
    void wrongCaptureResourceAndIncompleteExistingIntentBothFailClosed() {
        var f = order();
        var claim = expiry(f);
        captured(f, "different-payment");
        var before = durableCounts(f);
        assertThat(materialize(f, claim).decision().reason()).isEqualTo("CAPTURE_UNRESOLVED");
        assertThat(durableCounts(f)).isEqualTo(before);

        var incomplete = order();
        var current = expiry(incomplete);
        intent(incomplete, "CANCEL", incomplete.order(), null, null, true);
        before = durableCounts(incomplete);
        assertThat(materialize(incomplete, current).decision().reason()).isEqualTo("INCOMPLETE_COMPENSATION_BINDING");
        assertThat(durableCounts(incomplete)).isEqualTo(before);
    }

    @Test
    void wrongBranchAndAmbientTransactionCannotCreateIntent() {
        var f = order();
        var claim = persistence.initialClaim(f.order(), Duration.ofSeconds(30)).orElseThrow();
        assertThat(materialize(f, claim).decision().reason()).isEqualTo("NO_COMPENSATION_BRANCH");
        expireDeadline(f);
        var expiry = machine.claimExpired(f.order(), claim.token(), claim.generation());
        assertThat(expiry).isNotNull();
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                assertThatThrownBy(() -> materialize(f, expiry)).hasMessageContaining("no ambient transaction"));
        assertThat(durableCounts(f)).containsEntry("intents", 0L).containsEntry("obligations", 0L);
    }

    private CompensationMaterialization materialize(Fixture f, Claim claim) {
        return coordinator.materialize(f.order(), claim.token(), claim.generation());
    }

    private void expireLease(Fixture f) {
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, f.saga());
    }

    private record Fixture(String order, String reservation, UUID saga) { }
    private record StoredIntent(UUID id, UUID command, String operation, String key) { }

    private Fixture order() {
        var f = new Fixture("ord-" + UUID.randomUUID(), "res-" + UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                    reservation_id,correlation_id,created_at,updated_at,expire_at)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,
                    clock_timestamp()-interval '15 minutes',clock_timestamp(),clock_timestamp()+interval '5 minutes')
                """, f.order(), f.reservation(), f.order());
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation)
                VALUES (?,?,'RUNNING','SUCCESS','RESERVE')
                """, f.saga(), f.order());
        return f;
    }

    private void expireDeadline(Fixture f) {
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.order());
    }

    private Claim expiry(Fixture f) {
        expireDeadline(f);
        var token = machine.claimExpired(f.order());
        assertThat(token).isNotNull();
        return jdbc.queryForObject("""
                SELECT claim_token,generation,lease_until FROM sagas WHERE order_id=? AND claim_token=?
                """, (rs, row) -> new Claim(rs.getObject(1, UUID.class), rs.getLong(2), rs.getTimestamp(3).toInstant()),
                f.order(), token);
    }

    private void reservation(Fixture f, String state) {
        jdbc.update("UPDATE orders SET reservation_status=?,reservation_verified=true WHERE order_id=?", state, f.order());
    }

    private static String payment(Fixture f) { return "payment-" + f.order(); }

    private StoredIntent intent(Fixture f, String operation, String resource, String commitId, UUID attempt, boolean sent) {
        var command = UUID.randomUUID();
        var key = "REFUND".equals(operation) ? "payment:refund:" + f.order() + ":" + resource + ":v1"
                : "fixture:" + operation + ":" + command;
        var intent = new StoredIntent(UUID.randomUUID(), command, operation, key);
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,payment_attempt_id,idempotency_key,
                    request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation,status,
                    dispatch_authorized_at,dispatch_generation)
                SELECT ?,saga_id,?,?,?,?,jsonb_build_object('reservationId',?::text,'commitId',?::text),
                    '{}'::jsonb,?,'canonical-v1',generation,?,
                    CASE WHEN ? THEN clock_timestamp() END,CASE WHEN ? THEN generation END
                FROM sagas WHERE saga_id=?
                """, intent.id(), operation, command, attempt, key, resource, commitId, HASH,
                sent ? "DISPATCH_AUTHORIZED" : "AUTHORIZED", sent, sent, f.saga());
        return intent;
    }

    private void proof(Fixture f, StoredIntent intent, String resource, String entity, String status, String payload,
            UUID attempt, BigDecimal amount, String hash) {
        jdbc.update("""
                INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,resource_id,
                    evidence_version,intent_id,payment_attempt_id,status,payload,payload_hash,hash_schema_version,
                    command_id,command_payload_hash,evidence_hash,amount,currency,observed_at,received_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?,'canonical-v1',?,?,?,?,?,clock_timestamp(),clock_timestamp())
                """, UUID.randomUUID(), f.order(), attempt == null ? "inventory-service" : "payment-service",
                intent.operation(), entity, resource, UUID.randomUUID().toString(), intent.id(), attempt, status, payload,
                HASH, intent.command(), hash, HASH, amount, amount == null ? null : "VND");
    }

    private UUID captured(Fixture f, String evidenceResourceId) {
        var intent = intent(f, "CAPTURE", payment(f), null, null, false);
        var attempt = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency,payment_id,status,debit_evidence,final_at)
                SELECT ?,obligation_id,1,?,?,?,?,'canonical-v1',100.00,'VND',?,'SUCCEEDED','POSTED',clock_timestamp()
                FROM payment_obligations WHERE order_id=?
                """, attempt, intent.command(), intent.id(), intent.key(), HASH, payment(f), f.order());
        jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, intent.id());
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=?,successful_attempt_id=? WHERE order_id=?",
                attempt, attempt, f.order());
        proof(f, intent, evidenceResourceId, attempt.toString(), "SUCCEEDED",
                "{\"paymentId\":\"%s\",\"debitEvidence\":\"POSTED\"}".formatted(payment(f)), attempt, TOTAL, HASH);
        return attempt;
    }

    private Map<String, Object> durableCounts(Fixture f) {
        return jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM saga_intents WHERE saga_id=?) AS intents,
                    (SELECT count(*) FROM saga_obligations WHERE saga_id=?) AS obligations,
                    (SELECT count(*) FROM saga_steps WHERE saga_id=?) AS steps,
                    (SELECT count(*) FROM verified_evidence WHERE order_id=?) AS evidence,
                    (SELECT count(*) FROM outbox_events WHERE order_id=?) AS outbox
                """, f.saga(), f.saga(), f.saga(), f.order(), f.order());
    }
}
