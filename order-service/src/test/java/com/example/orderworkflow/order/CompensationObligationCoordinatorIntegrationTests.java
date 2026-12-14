package com.example.orderworkflow.order;

import static com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction.CANCEL;
import static com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction.REFUND;
import static com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction.RELEASE;
import static com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction.TERMINAL_CHECK;
import static com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction.UNDO_COMMIT;
import static com.example.orderworkflow.order.repository.OrderStateRepository.CompensationAction.WAITING;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository.CompensationDecision;
import com.example.orderworkflow.order.repository.OrderStateRepository.IntentIdentity;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.service.CompensationObligationCoordinator;
import com.example.orderworkflow.order.service.OrderStateMachine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class CompensationObligationCoordinatorIntegrationTests {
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
    @Autowired CompensationObligationCoordinator coordinator;

    @Test
    void validatesBranchAndClaimAcrossExpiry() {
        var f = order();
        var old = persistence.initialClaim(f.order(), Duration.ofSeconds(30)).orElseThrow();
        assertThat(coordinator.evaluate(f.order(), old.token(), old.generation()).reason())
                .isEqualTo("NO_COMPENSATION_BRANCH");
        expireDeadline(f);
        var holder = machine.claimExpired(f.order(), old.token(), old.generation());
        assertThat(holder).isNotNull();
        assertThat(coordinator.evaluate(f.order(), old.token(), old.generation()).reason()).isEqualTo("NO_CURRENT_CLAIM");
        assertThat(coordinator.evaluate(f.order(), holder.token(), old.generation()).reason()).isEqualTo("NO_CURRENT_CLAIM");
        assertThat(machine.confirm(f.order(), holder.token(), holder.generation())).isEqualTo(OrderStateMachine.Transition.REJECTED);
        assertThat(machine.startCompensation(f.order(), holder.token(), holder.generation(), "INVENTORY_REJECTED"))
                .isEqualTo(OrderStateMachine.Transition.REJECTED);
        jdbc.update("UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds', "
                + "lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?", f.saga());
        assertThat(coordinator.evaluate(f.order(), holder.token(), holder.generation()).reason()).isEqualTo("NO_CURRENT_CLAIM");
    }

    @Test
    void failureWinsAndUsesTheExistingFailedTerminalGuard() {
        var f = order();
        var claim = persistence.initialClaim(f.order(), Duration.ofSeconds(30)).orElseThrow();
        var reserve = intent(f, "RESERVE", f.reservation(), null, null, true);
        reservation(f, "REJECTED");
        proof(f, reserve, f.reservation(), f.reservation(), "REJECTED", "{}", null, null, HASH);
        assertThat(machine.startCompensation(f.order(), claim.token(), claim.generation(), "INVENTORY_REJECTED"))
                .isEqualTo(OrderStateMachine.Transition.APPLIED);
        expireDeadline(f);
        assertThat(machine.claimExpired(f.order(), claim.token(), claim.generation())).isNull();
        assertThat(evaluate(f, claim).action()).isEqualTo(TERMINAL_CHECK);
        assertThat(durableCounts(f)).containsEntry("outbox", 0L);
        assertThat(machine.fail(f.order(), claim.token(), claim.generation())).isEqualTo(OrderStateMachine.Transition.APPLIED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "IN_PROGRESS", "FAILED", "SUCCEEDED"})
    void projectionAloneNeverResolvesCapture(String projection) {
        var f = order();
        var claim = expiry(f);
        jdbc.update("UPDATE orders SET capture_status=? WHERE order_id=?", projection, f.order());
        assertThat(evaluate(f, claim).reason()).isEqualTo("CAPTURE_UNRESOLVED");
    }

    @Test
    void lateReserveNeedsCancelAndCancelDoesNotResolveOriginalDispatch() {
        var f = order();
        var claim = expiry(f);
        var reserve = intent(f, "RESERVE", f.reservation(), null, null, true);
        assertThat(evaluate(f, claim).action()).isEqualTo(CANCEL);
        var cancel = intent(f, "CANCEL", f.order(), null, null, true);
        proof(f, cancel, f.order(), f.order(), "CANCELLATION_RECORDED",
                "{\"reservationStatus\":\"NOT_CREATED\"}", null, null, HASH);
        var waiting = evaluate(f, claim);
        assertThat(waiting.reason()).isEqualTo("TERMINAL_PROOF_OR_OBLIGATIONS_OPEN");
        assertThat(waiting.existingIntent()).isEqualTo(new IntentIdentity(reserve.command(), reserve.key(), HASH));
        assertThat(machine.expire(f.order(), claim.token(), claim.generation()))
                .isEqualTo(OrderStateMachine.Transition.REJECTED);
    }

    @Test
    void exactReservedReleasesButExistingUncertainCancelKeepsItsIdentity() {
        var f = order();
        var claim = expiry(f);
        reservation(f, "RESERVED");
        var reserve = intent(f, "RESERVE", f.reservation(), null, null, true);
        proof(f, reserve, f.reservation(), f.reservation(), "RESERVED", "{}", null, null, "b".repeat(64));
        assertThat(evaluate(f, claim).action()).isEqualTo(WAITING);
        proof(f, reserve, f.reservation(), f.reservation(), "RESERVED", "{}", null, null, HASH);
        assertThat(evaluate(f, claim).action()).isEqualTo(RELEASE);
        var cancel = intent(f, "CANCEL", f.order(), null, null, true);
        var decision = evaluate(f, claim);
        assertThat(decision.action()).isEqualTo(WAITING);
        assertThat(decision.existingIntent()).isEqualTo(new IntentIdentity(cancel.command(), cancel.key(), HASH));
    }

    @Test
    void commitUncertaintyBlocksInventoryAndAllowsExactFullRefund() {
        var f = order();
        var claim = expiry(f);
        reservation(f, "RESERVED");
        var reserve = intent(f, "RESERVE", f.reservation(), null, null, true);
        proof(f, reserve, f.reservation(), f.reservation(), "RESERVED", "{}", null, null, HASH);
        var commit = intent(f, "COMMIT", f.reservation(), "commit-1", null, true);
        var waiting = evaluate(f, claim);
        assertThat(waiting.reason()).isEqualTo("COMMIT_UNRESOLVED");
        assertThat(waiting.existingIntent()).isEqualTo(new IntentIdentity(commit.command(), commit.key(), HASH));
        var attempt = captured(f);
        var decision = evaluate(f, claim);
        assertThat(decision.action()).isEqualTo(REFUND);
        assertThat(decision.resourceId()).isEqualTo(payment(f));
        assertThat(decision.attemptId()).isEqualTo(attempt);
        assertThat(decision.amount()).isEqualByComparingTo(TOTAL);
        assertThat(decision.currency()).isEqualTo("VND");
        var refund = intent(f, "REFUND", payment(f), null, attempt, true);
        assertThat(evaluate(f, claim).existingIntent()).isEqualTo(new IntentIdentity(refund.command(), refund.key(), HASH));
        proof(f, refund, payment(f), "refund-" + f.order(), "FAILED",
                refundBody(f), attempt, TOTAL, HASH);
        assertThat(evaluate(f, claim).reason()).isEqualTo("REFUND_MANUAL");
    }

    @Test
    void refundIsEligibleWithNullableCaptureResourceId() {
        var f = order();
        var claim = expiry(f);
        var attempt = captured(f, null);

        var decision = evaluate(f, claim);
        assertThat(decision.action()).isEqualTo(REFUND);
        assertThat(decision.resourceId()).isEqualTo(payment(f));
        assertThat(decision.attemptId()).isEqualTo(attempt);
        assertThat(decision.amount()).isEqualByComparingTo(TOTAL);
        assertThat(decision.currency()).isEqualTo("VND");
    }

    @Test
    void refundWaitsWhenNonNullCaptureResourceIdDoesNotMatchPayment() {
        var f = order();
        var claim = expiry(f);
        captured(f, "other-" + payment(f));

        var decision = evaluate(f, claim);
        assertThat(decision.action()).isEqualTo(WAITING);
        assertThat(decision.reason()).isEqualTo("CAPTURE_UNRESOLVED");
    }

    @Test
    void undoRequiresExactCommitAndConsistentProjection() {
        var f = order();
        var claim = expiry(f);
        reservation(f, "RESERVED");
        var commit = intent(f, "COMMIT", f.reservation(), "commit-1", null, true);
        proof(f, commit, f.reservation(), f.reservation(), "COMMITTED",
                "{\"commitId\":\"commit-1\"}", null, null, HASH);
        assertThat(evaluate(f, claim).reason()).isEqualTo("INVENTORY_PROJECTION_PENDING");
        reservation(f, "COMMITTED");
        assertThat(evaluate(f, claim).action()).isEqualTo(UNDO_COMMIT);
        assertThat(evaluate(f, claim).commitId()).isEqualTo("commit-1");
        var other = intent(f, "COMMIT", f.reservation(), "commit-2", null, true);
        proof(f, other, f.reservation(), f.reservation(), "COMMITTED",
                "{\"commitId\":\"commit-2\"}", null, null, HASH);
        assertThat(evaluate(f, claim).reason()).isEqualTo("INVENTORY_EVIDENCE_CONFLICT");
    }

    @Test
    void completedReleaseAndRefundAreNotRepeatedAndTerminalPredicateIsShared() {
        var f = order();
        var claim = expiry(f);
        var attempt = captured(f);
        var refund = intent(f, "REFUND", payment(f), null, attempt, true);
        proof(f, refund, payment(f), "refund-" + f.order(), "SUCCEEDED",
                refundBody(f), attempt, TOTAL, HASH);
        reservation(f, "RELEASED");
        var release = intent(f, "RELEASE", f.reservation(), null, null, true);
        proof(f, release, f.reservation(), f.reservation(), "RELEASED", "{}", null, null, HASH);
        var obligation = new SagaPersistenceRepository.Obligation(UUID.randomUUID(), "INVENTORY_RELEASE",
                "inventory-service", f.reservation());
        assertThat(persistence.openObligation(f.order(), claim.token(), claim.generation(), obligation)).isTrue();
        assertThat(evaluate(f, claim).reason()).isEqualTo("TERMINAL_PROOF_OR_OBLIGATIONS_OPEN");
        assertThat(machine.expire(f.order(), claim.token(), claim.generation()))
                .isEqualTo(OrderStateMachine.Transition.REJECTED);
        var evidence = jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE intent_id=?", UUID.class, release.id());
        assertThat(persistence.closeObligation(f.order(), claim.token(), claim.generation(), obligation.id(), evidence)).isTrue();

        var orderBefore = jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", f.order());
        var sagaBefore = jdbc.queryForMap("SELECT * FROM sagas WHERE saga_id=?", f.saga());
        var durableBefore = durableCounts(f);
        var decision = evaluate(f, claim);
        assertThat(decision.action()).isEqualTo(TERMINAL_CHECK);
        assertThat(evaluate(f, claim)).isEqualTo(decision);
        assertThat(jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", f.order())).isEqualTo(orderBefore);
        assertThat(jdbc.queryForMap("SELECT * FROM sagas WHERE saga_id=?", f.saga())).isEqualTo(sagaBefore);
        assertThat(durableCounts(f)).isEqualTo(durableBefore);
        assertThat(durableBefore).containsEntry("outbox", 0L);
        assertThat(machine.expire(f.order(), claim.token(), claim.generation())).isEqualTo(OrderStateMachine.Transition.APPLIED);
        assertThat(durableCounts(f)).containsEntry("outbox", 1L);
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

    private CompensationDecision evaluate(Fixture f, Claim claim) {
        return coordinator.evaluate(f.order(), claim.token(), claim.generation());
    }

    private void reservation(Fixture f, String state) {
        jdbc.update("UPDATE orders SET reservation_status=?,reservation_verified=true WHERE order_id=?", state, f.order());
    }

    private static String payment(Fixture f) { return "payment-" + f.order(); }

    private static String refundBody(Fixture f) {
        return "{\"paymentId\":\"%s\",\"refundId\":\"refund-%s\"}".formatted(payment(f), f.order());
    }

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

    private UUID captured(Fixture f) {
        return captured(f, payment(f));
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
