package com.example.orderworkflow.order;

import static com.example.orderworkflow.order.service.OrderStateMachine.Transition.APPLIED;
import static com.example.orderworkflow.order.service.OrderStateMachine.Transition.REJECTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Action;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Obligation;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.InventoryEvidence;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.RefundEvidence;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.Outcome;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.VerifiedEvidence;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class CompensationContinuationIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String AT = "2026-12-16T00:00:00Z";
    private static final String INVENTORY = "inventory-service";
    private static final String PAYMENT = "payment-service";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired OrderStateMachine machine;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired OrderEvidenceIntake intake;
    @Autowired CompensationIntentCoordinator intents;
    @Autowired CompensationContinuationCoordinator continuation;
    @Autowired DurableRetryRepository retry;
    private ContinuationBranch branch = ContinuationBranch.EXPIRY;

    private final String order = "ord-" + UUID.randomUUID();
    private final String reservation = "res-" + order;
    private final String payment = "pay-" + order;
    private final String commit = "commit-" + order;
    private final UUID saga = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private Claim claim;

    @Test
    void verifiedReleaseClosesFailureAndReplayPreservesTheSingleTerminalEvent() throws Exception {
        pending();
        reserve();
        capture("FAILED");
        assertThat(machine.startCompensation(order, claim.token(), claim.generation(), "PAYMENT_FAILED")).isEqualTo(APPLIED);
        branch = ContinuationBranch.FAILURE;
        var release = compensation("RELEASE");
        var proof = accept(release, "RELEASED", json.createObjectNode().put("reservationId", reservation)
                .put("orderId", order).put("status", "RELEASED").put("releasedAt", AT));
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(outbox()).isEmpty();
        assertThat(tick(new InventoryEvidence(proof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(obligations()).containsExactly(Map.of("type", "INVENTORY_RELEASE", "status", "CLOSED",
                "related_entity_id", reservation));
        var beforeReplay = snapshot();
        assertThat(tick(new InventoryEvidence(proof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(snapshot()).isEqualTo(beforeReplay);
        var evidence = evidenceRows();
        assertThat(tick().outcome()).isEqualTo(Outcome.TERMINAL_APPLIED);
        assertTerminal("FAILED", "OrderFailed", release);
        var terminal = snapshot();
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(snapshot()).isEqualTo(terminal);
        assertThat(evidenceRows()).isEqualTo(evidence);
    }

    @Test
    void committedReleaseSendWithUnknownOutcomeHoldsUntilSuccessorAppliesVerifiedProof() throws Exception {
        pending();
        reserve();
        enterExpiry();
        var materialized = tick();
        assertThat(materialized.outcome()).isEqualTo(Outcome.INTENT_CREATED);
        var release = materialized.materialization().createdIntent();
        assertThat(release.operation()).isEqualTo("RELEASE");
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, release.id());
        var previous = claim;
        var owner = new Owner(previous.token(), previous.generation());
        assertThat(retry.enroll(step, owner, continuationTestPolicy())).isTrue();
        var slot = retry.await(step, owner).orElseThrow();
        var send = retry.consume(slot, owner).orElseThrow();

        // A separate read sees the committed SEND, before any simulated owner response.
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(send.action()).isEqualTo(Action.SEND);
        assertThat(send.intentId()).isEqualTo(release.id());
        assertThat(send.commandId()).isEqualTo(release.commandId());
        assertThat(send.key()).isEqualTo(release.key());
        assertThat(send.hash()).isEqualTo(release.hash());
        assertThat(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM saga_attempts a JOIN saga_steps s USING(step_id)
                    JOIN saga_intents i USING(intent_id)
                    WHERE a.attempt_id=? AND a.kind='SEND' AND i.intent_id=? AND i.dispatch_generation=?
                      AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_authorized_at=a.started_at
                )
                """, Boolean.class, send.attemptId(), release.id(), previous.generation())).isTrue();
        assertThat(retry.consume(slot, owner)).isEmpty();

        assertThat(retry.complete(step, owner, send.attemptId(), Observation.UNKNOWN, null, null)).isTrue();
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(obligations()).containsExactly(Map.of("type", "INVENTORY_RELEASE", "status", "OPEN",
                "related_entity_id", reservation));
        assertThat(outbox()).isEmpty();

        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, saga);
        claim = machine.takeOverExpiredWithAuthority(order, previous.token(), previous.generation());
        assertThat(claim).isNotNull();
        assertThat(claim.generation()).isEqualTo(previous.generation() + 1);
        assertThat(retry.consume(slot, owner)).isEmpty();

        var proof = new InventoryEvidence(releaseProof(release));
        assertThat(continuation.tick(order, previous, branch, Optional.of(proof)).outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(outbox()).isEmpty();
        assertThat(tick(proof).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(persistence.findOpenObligations(order)).isEmpty();
        assertThat(outbox()).isEmpty();
        assertThat(tick().outcome()).isEqualTo(Outcome.TERMINAL_APPLIED);
        assertTerminal("EXPIRED", "OrderExpired", release);
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(outbox()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                Integer.class, step)).isOne();
    }

    @Test
    void materializedReleaseSurvivesTakeoverAndRecoveryInvalidatesAbandonedWaiter() throws Exception {
        pending();
        reserve();
        enterExpiry();
        var release = tick().materialization().createdIntent();
        assertThat(release.operation()).isEqualTo("RELEASE");
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, release.id());
        assertThat(jdbc.queryForMap("""
                SELECT st.retry_revision, st.retry_waiter, i.dispatch_authorized_at
                FROM saga_steps st JOIN saga_intents i USING(intent_id) WHERE st.step_id=?
                """, step)).containsEntry("retry_revision", null).containsEntry("retry_waiter", null)
                .containsEntry("dispatch_authorized_at", null);

        // The first claimant stopped after materialization, before registering retry state.
        Claim materializer = claim;
        takeOverForReleaseFixture();
        var enrollingOwner = new Owner(claim.token(), claim.generation());
        var staleOwner = new Owner(materializer.token(), materializer.generation());
        assertThat(retry.enroll(step, staleOwner, continuationTestPolicy())).isFalse();
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(retry.enroll(step, enrollingOwner, continuationTestPolicy())).isTrue();
        var abandoned = retry.await(step, enrollingOwner).orElseThrow();

        // A second stop leaves a live waiter but no committed SEND; recovery fences the old nonce.
        takeOverForReleaseFixture();
        var successor = new Owner(claim.token(), claim.generation());
        assertThat(retry.consume(abandoned, enrollingOwner)).isEmpty();
        assertThat(retry.recover(step, successor)).isTrue();
        assertThat(retry.consume(abandoned, successor)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=?", Integer.class, step))
                .isZero();
        assertThat(outbox()).isEmpty();

        var fresh = retry.await(step, successor).orElseThrow();
        assertThat(fresh.revision()).isGreaterThan(abandoned.revision());
        assertThat(fresh.nonce()).isNotEqualTo(abandoned.nonce());
        var send = retry.consume(fresh, successor).orElseThrow();
        assertThat(send.action()).isEqualTo(Action.SEND);
        assertThat(send.intentId()).isEqualTo(release.id());
        assertThat(send.commandId()).isEqualTo(release.commandId());
        assertThat(send.key()).isEqualTo(release.key());
        assertThat(send.hash()).isEqualTo(release.hash());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                Integer.class, step)).isOne();
        assertThat(obligations()).containsExactly(Map.of("type", "INVENTORY_RELEASE", "status", "OPEN",
                "related_entity_id", reservation));
        assertThat(outbox()).isEmpty();
    }

    private void takeOverForReleaseFixture() {
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, saga);
        var previous = claim;
        claim = machine.takeOverExpiredWithAuthority(order, previous.token(), previous.generation());
        assertThat(claim).isNotNull();
        assertThat(claim.generation()).isEqualTo(previous.generation() + 1);
    }

    @Test
    void expiryRequiresUndoAndRefundThenRollsBackAndReplaysTerminalAtomically() throws Exception {
        prepareCapturedExpiry();
        var refund = compensation("REFUND");
        var undo = compensation("UNDO_COMMIT");
        var undoProof = accept(undo, "RELEASED", json.createObjectNode().put("commitId", commit)
                .put("undoId", json.readTree(undo.payload()).required("undoId").asText()));
        assertThat(tick(new InventoryEvidence(undoProof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(outbox()).isEmpty();
        var refundProof = accept(refund, "SUCCEEDED", refundResult());
        Claim previous = claim;
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, saga);
        UUID successor = machine.takeOverExpired(order, previous.token(), previous.generation());
        assertThat(successor).isNotNull();
        claim = currentClaim();
        assertThat(claim.token()).isEqualTo(successor).isNotEqualTo(previous.token());
        assertThat(claim.generation()).isEqualTo(previous.generation() + 1);
        var before = snapshot();
        assertThat(continuation.tick(order, previous, branch, Optional.of(new RefundEvidence(refundProof))).outcome())
                .isEqualTo(Outcome.REJECTED);
        var staleGeneration = new Claim(claim.token(), previous.generation(), claim.leaseUntil());
        assertThat(continuation.tick(order, staleGeneration, branch, Optional.of(new RefundEvidence(refundProof))).outcome())
                .isEqualTo(Outcome.REJECTED);
        assertThat(tick(new InventoryEvidence(refundProof)).outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(snapshot()).isEqualTo(before);

        assertThat(tick(new RefundEvidence(refundProof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(outbox()).isEmpty();
        assertThat(obligations()).containsExactly(
                Map.of("type", "INVENTORY_UNDO_COMMIT", "status", "CLOSED", "related_entity_id", reservation),
                Map.of("type", "PAYMENT_REFUND", "status", "CLOSED", "related_entity_id", payment));
        var completeProgress = snapshot();
        jdbc.execute("ALTER TABLE outbox_events ADD CONSTRAINT test_terminal_outbox_failure CHECK (false) NOT VALID");
        try {
            assertThatThrownBy(this::tick)
                    .hasStackTraceContaining("test_terminal_outbox_failure");
            assertThat(snapshot()).isEqualTo(completeProgress);
        } finally {
            jdbc.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_terminal_outbox_failure");
        }
        assertThat(tick().outcome()).isEqualTo(Outcome.TERMINAL_APPLIED);
        assertTerminal("EXPIRED", "OrderExpired", undo);
        var terminal = snapshot();
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(snapshot()).isEqualTo(terminal);
        assertThat(evidenceRows()).isEqualTo(completeProgress.get("evidence"));
    }

    @Test
    void cancelProgressCannotDischargeOriginalReserveOrUnrelatedClosure() throws Exception {
        pending();
        forwardInventory("RESERVE");
        enterExpiry();
        var cancel = compensation("CANCEL");
        var proof = accept(cancel, "CANCELLATION_RECORDED", json.createObjectNode().put("reservationStatus", "NOT_CREATED"));
        assertThat(tick(new InventoryEvidence(proof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(persistence.findOpenObligations(order)).isEmpty();
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(outbox()).isEmpty();
        var technical = new Obligation(UUID.randomUUID(), "RESERVE_CLOSURE", INVENTORY, reservation);
        assertThat(persistence.openObligation(order, claim.token(), claim.generation(), technical)).isTrue();
        var beforeReplay = snapshot();
        assertThat(tick(new InventoryEvidence(proof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(persistence.findOpenObligations(order)).containsExactly(technical);
        assertThat(snapshot()).isEqualTo(beforeReplay);
    }

    @Test
    void finalFailedRefundPreservesOpenObligationAndOriginalIntentForManualHandling() throws Exception {
        prepareCapturedExpiry();
        var refund = compensation("REFUND");
        var undo = compensation("UNDO_COMMIT");
        UUID undoProof = accept(undo, "RELEASED", json.createObjectNode().put("commitId", commit)
                .put("undoId", json.readTree(undo.payload()).required("undoId").asText()));
        assertThat(tick(new InventoryEvidence(undoProof)).outcome()).isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        var proof = accept(refund, "FAILED", refundResult());
        var before = snapshot();
        assertThat(tick(new RefundEvidence(proof)).outcome()).isEqualTo(Outcome.REJECTED);
        var decision = tick().materialization();
        assertThat(decision.createdIntent()).isNull();
        assertThat(decision.decision().reason()).isEqualTo("REFUND_MANUAL");
        assertThat(decision.decision().existingIntent().key()).isEqualTo(refund.key());
        assertThat(decision.decision().existingIntent().commandId()).isEqualTo(refund.commandId());
        assertThat(decision.decision().existingIntent().hash()).isEqualTo(refund.hash());
        assertThat(persistence.findOpenObligations(order)).singleElement()
                .satisfies(o -> assertThat(o.type()).isEqualTo("PAYMENT_REFUND"));
        assertThat(tick().outcome()).isEqualTo(Outcome.WAITING);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(outbox()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "IN_PROGRESS"})
    void unresolvedCaptureBlocksExpiryClaimOrCompensation(String status) {
        pending();
        jdbc.update("UPDATE orders SET capture_status=?,expire_at=clock_timestamp() WHERE order_id=?", status, order);
        var expiry = machine.claimExpired(order, claim.token(), claim.generation());
        if ("UNKNOWN".equals(status)) {
            assertThat(expiry).isNull();
        } else {
            assertThat(expiry).isNotNull();
            claim = expiry;
            var before = snapshot();
            assertThat(tick().materialization().decision().reason()).isEqualTo("CAPTURE_UNRESOLVED");
            assertThat(snapshot()).isEqualTo(before);
        }
        assertThat(outbox()).isEmpty();
    }

    @Test
    void unresolvedCommitDoesNotFallThroughToInventoryIntent() throws Exception {
        pending();
        reserve();
        forwardInventory("COMMIT");
        enterExpiry();
        var before = snapshot();
        assertThat(tick().materialization().decision().reason()).isEqualTo("COMMIT_UNRESOLVED");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void terminalWriteRechecksExhaustionAfterTerminalCheckHint() throws Exception {
        pending();
        reserve();
        enterExpiry();
        var release = compensation("RELEASE");
        assertThat(tick(new InventoryEvidence(releaseProof(release))).outcome())
                .isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        var hint = intents.materializeContinuation(order, claim.token(), claim.generation(), branch);
        assertThat(hint.decision().action().name()).isEqualTo("TERMINAL_CHECK");
        // Emulate the competing committed Saga hold between the two independent transactions.
        jdbc.update("UPDATE sagas SET status='COMPENSATION_FAILED' WHERE saga_id=?", saga);
        var before = snapshot();
        assertThat(machine.finishCompensationContinuation(order, claim.token(), claim.generation(), branch,
                Duration.ofSeconds(1))).isEqualTo(REJECTED);
        assertThat(tick().materialization().decision().reason()).isEqualTo("COMPENSATION_EXHAUSTED");
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void exhaustedSagaHoldsUntilExactProofRestoresTheBranch(boolean failure) throws Exception {
        pending();
        reserve();
        if (failure) {
            capture("FAILED");
            assertThat(machine.startCompensation(order, claim.token(), claim.generation(), "PAYMENT_FAILED")).isEqualTo(APPLIED);
            branch = ContinuationBranch.FAILURE;
        } else {
            enterExpiry();
        }
        var created = tick().materialization().createdIntent();
        assertThat(created.operation()).isEqualTo("RELEASE");
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, created.id());
        var owner = new Owner(claim.token(), claim.generation());
        assertThat(retry.enroll(step, owner, continuationTestPolicy())).isTrue();
        // Existing exhaustion fixture pattern. No destination call is made for these historical SEND outcomes.
        for (int send = 0; send < 5; send++) {
            var started = retry.consume(retry.await(step, owner).orElseThrow(), owner).orElseThrow();
            assertThat(retry.complete(step, owner, started.attemptId(), Observation.TRANSIENT_RESEND_ELIGIBLE,
                    null, "SIMULATED_TEMPORARY")).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM sagas WHERE saga_id=?", String.class, saga))
                .isEqualTo("COMPENSATION_FAILED");
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, order))
                .isEqualTo(failure ? "COMPENSATION_FAILED" : "EXPIRING");
        var held = snapshot();
        assertThat(tick().materialization().decision().reason()).isEqualTo("COMPENSATION_EXHAUSTED");
        assertThat(snapshot()).isEqualTo(held);

        assertThat(tick(new InventoryEvidence(releaseProof(created))).outcome())
                .isEqualTo(Outcome.EVIDENCE_APPLIED_OR_REPLAYED);
        assertThat(jdbc.queryForObject("SELECT status FROM sagas WHERE saga_id=?", String.class, saga))
                .isEqualTo("COMPENSATING");
        assertThat(persistence.findOpenObligations(order)).isEmpty();
        assertThat(outbox()).isEmpty();
        assertThat(tick().outcome()).isEqualTo(Outcome.TERMINAL_APPLIED);
        assertTerminal(failure ? "FAILED" : "EXPIRED", failure ? "OrderFailed" : "OrderExpired", created);
    }

    private OrderRetryPolicyConfig continuationTestPolicy() {
        var delay = Duration.ofNanos(1000);
        return new OrderRetryPolicyConfig("continuation-test", Collections.nCopies(4, delay),
                Duration.ZERO, delay, delay, delay, Duration.ofSeconds(5), Duration.ofSeconds(30), delay);
    }

    private UUID releaseProof(Intent release) throws Exception {
        return accept(release, "RELEASED", json.createObjectNode().put("reservationId", reservation)
                .put("orderId", order).put("status", "RELEASED").put("releasedAt", AT));
    }

    private CompensationContinuationCoordinator.TickResult tick() {
        return continuation.tick(order, claim, branch, Optional.empty());
    }

    private CompensationContinuationCoordinator.TickResult tick(VerifiedEvidence evidence) {
        return continuation.tick(order, claim, branch, Optional.of(evidence));
    }

    private void pending() {
        jdbc.update("INSERT INTO users(principal_id,username,password_hash,status) VALUES (?,?,?,'ACTIVE')",
                order, order, "unused-fixture-hash");
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                    reservation_id,correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,
                    clock_timestamp()-interval '15 minutes',clock_timestamp(),clock_timestamp()+interval '5 minutes',
                    ?,'VERIFIED','MOCK_ACCOUNT',clock_timestamp(),'consent')
                """, order, reservation, order, order);
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch) VALUES (?,?,'RUNNING','SUCCESS')", saga, order);
        claim = persistence.initialClaim(order, Duration.ofSeconds(60)).orElseThrow();
    }

    private void reserve() throws Exception {
        accept(forwardInventory("RESERVE"), "RESERVED", json.createObjectNode().put("reservationId", reservation)
                .put("orderId", order).put("status", "RESERVED").put("reservedAt", AT).putNull("reasonCode"));
        machine.recordReservation(order, claim.token(), claim.generation(), "RESERVED", true, null);
    }

    private void prepareCapturedExpiry() throws Exception {
        pending();
        reserve();
        capture("SUCCEEDED");
        UUID evidence = accept(forwardInventory("COMMIT"), "COMMITTED", json.createObjectNode().put("commitId", commit));
        assertThat(machine.applyReservationEvidence(order, claim.token(), claim.generation(), evidence)).isTrue();
        enterExpiry();
    }

    private void enterExpiry() {
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", order);
        claim = machine.claimExpired(order, claim.token(), claim.generation());
        assertThat(claim).isNotNull();
    }

    private Intent forwardInventory(String operation) {
        UUID id = UUID.randomUUID();
        var payload = json.createObjectNode().put("operation", operation).put("orderId", order)
                .put("reservationId", reservation).put("intentId", id.toString());
        String key;
        if ("COMMIT".equals(operation)) {
            payload.put("commitId", commit);
            key = "inventory:commit:" + order + ":" + reservation + ":v1";
        } else {
            payload.put("storeId", "store").putArray("items").addObject().put("sku", "SKU").put("quantity", 1);
            key = "reserve:" + order + ":v1";
        }
        var intent = new Intent(id, operation, UUID.randomUUID(), key, CanonicalJson.encode(payload),
                CanonicalJson.sha256(payload), "canonical-v1");
        assertThat(persistence.insertIntent(order, claim.token(), claim.generation(), intent)).isTrue();
        historicalSend(intent);
        return intent;
    }

    private void capture(String status) throws Exception {
        UUID obligation = jdbc.queryForObject("SELECT obligation_id FROM payment_obligations WHERE order_id=?",
                UUID.class, order);
        UUID intentId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        String key = "payment:capture:" + obligation + ":" + attempt + ":v1";
        var payload = json.createObjectNode().put("operation", "CAPTURE").put("orderId", order)
                .put("obligationId", obligation.toString()).put("attemptId", attempt.toString())
                .put("ownerPrincipalId", order).put("amount", "100.00").put("currency", "VND")
                .put("intentId", intentId.toString()).put("commandId", commandId.toString());
        var intent = new Intent(intentId, "CAPTURE", commandId, key, CanonicalJson.encode(payload),
                CanonicalJson.sha256(payload), "canonical-v1");
        // Restore the already-issued forward Attempt. Its outcome enters only through verified Evidence.
        jdbc.update("""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,
                    request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation,status,
                    dispatch_authorized_at,dispatch_generation)
                VALUES (?,?,'CAPTURE',?,?,?::jsonb,?::jsonb,?,'canonical-v1',?,'DISPATCH_AUTHORIZED',clock_timestamp(),?)
                """, intent.id(), saga, intent.commandId(), key, intent.payload(), intent.payload(), intent.hash(),
                claim.generation(), claim.generation());
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                    payload_hash,hash_schema_version,amount,currency)
                VALUES (?,?,1,?,?,?,?,'canonical-v1',100.00,'VND')
                """, attempt, obligation, commandId, intentId, key, intent.hash());
        jdbc.update("UPDATE saga_intents SET payment_attempt_id=? WHERE intent_id=?", attempt, intentId);
        jdbc.update("UPDATE payment_obligations SET current_attempt_id=? WHERE order_id=?", attempt, order);
        UUID proof = accept(intent, status, json.createObjectNode().put("paymentId", payment)
                .put("debitEvidence", "SUCCEEDED".equals(status) ? "POSTED" : "NO_DEBIT").put("retryable", false));
        assertThat(persistence.applyCaptureEvidence(order, claim.token(), claim.generation(), proof)).isTrue();
    }

    private Intent compensation(String operation) {
        var result = tick();
        assertThat(result.outcome()).isEqualTo(Outcome.INTENT_CREATED);
        var intent = result.materialization().createdIntent();
        assertThat(intent).isNotNull();
        assertThat(intent.operation()).isEqualTo(operation);
        historicalSend(intent);
        return intent;
    }

    // Test fixture for a committed SEND that occurred before the caller-driven progress starts.
    private void historicalSend(Intent intent) {
        jdbc.update("""
                UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_generation=issued_generation,
                    dispatch_authorized_at=clock_timestamp() WHERE intent_id=?
                """, intent.id());
        jdbc.update("UPDATE saga_steps SET attempt_count=1 WHERE intent_id=?", intent.id());
        jdbc.update("""
                INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at)
                SELECT gen_random_uuid(),step_id,'SEND',1,i.dispatch_authorized_at
                FROM saga_steps st JOIN saga_intents i USING(intent_id) WHERE intent_id=?
                """, intent.id());
    }

    private UUID accept(Intent intent, String status, ObjectNode result) throws Exception {
        boolean capture = "CAPTURE".equals(intent.operation());
        boolean financial = capture || "REFUND".equals(intent.operation());
        String source = financial ? PAYMENT : INVENTORY;
        String resource = capture ? null : financial ? payment : "CANCEL".equals(intent.operation()) ? order : reservation;
        String wireId = UUID.randomUUID().toString();
        var envelope = json.createObjectNode().put("sourceService", source).put("operation", intent.operation())
                .put("orderId", order).put("commandId", intent.commandId().toString()).put("intentId", intent.id().toString())
                .put("attemptId", financial ? attempt.toString() : null).put("resourceId", resource)
                .put("resourceVersion", 1).put("evidenceId", wireId).put("observedAt", AT)
                .put("commandPayloadHash", intent.hash()).put("amount", financial ? "100.00" : null)
                .put("currency", financial ? "VND" : null).put("reasonCode", "FAILED".equals(status) ? "DECLINED" : null)
                .put("status", status);
        envelope.put("evidenceHash", CanonicalJson.sha256(envelope));
        var journal = envelope.deepCopy().put("commandKey", intent.key()).putNull("closure").putNull("tombstone");
        journal.set("result", result);
        byte[] ownerProof = json.writeValueAsBytes(journal);
        var receipt = intake.intakeHttp(source, "evidence:" + source + ":" + intent.operation() + ":" + wireId + ":v1",
                intent.commandId().toString(), json.writeValueAsBytes(envelope), facts -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return ownerProof;
                });
        assertThat(receipt.disposition()).isEqualTo(OrderEvidenceIntake.Disposition.ACCEPTED);
        return jdbc.queryForObject("""
                SELECT evidence_id FROM verified_evidence WHERE order_id=? AND payload->'_envelope'->>'evidenceId'=?
                """, UUID.class, order, wireId);
    }

    private ObjectNode refundResult() {
        return json.createObjectNode().put("paymentId", payment).put("refundId", "refund-" + order);
    }

    private Claim currentClaim() {
        return jdbc.queryForObject("SELECT claim_token,generation,lease_until FROM sagas WHERE saga_id=?",
                (rs, n) -> new Claim(rs.getObject(1, UUID.class), rs.getLong(2), rs.getTimestamp(3).toInstant()), saga);
    }

    private List<Map<String, Object>> obligations() {
        return jdbc.queryForList("SELECT type,status,related_entity_id FROM saga_obligations WHERE order_id=? ORDER BY type", order);
    }

    private List<Map<String, Object>> outbox() {
        return jdbc.queryForList("SELECT * FROM outbox_events WHERE order_id=?", order);
    }

    private List<String> evidenceRows() {
        return jdbc.queryForList("SELECT to_jsonb(e)::text FROM verified_evidence e WHERE order_id=? ORDER BY evidence_id",
                String.class, order);
    }

    private Map<String, Object> snapshot() {
        return Map.of("order", jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", order),
                "saga", jdbc.queryForMap("SELECT * FROM sagas WHERE saga_id=?", saga),
                "obligations", jdbc.queryForList("SELECT * FROM saga_obligations WHERE order_id=? ORDER BY obligation_id", order),
                "intents", jdbc.queryForList("SELECT * FROM saga_intents WHERE saga_id=? ORDER BY intent_id", saga),
                "evidence", evidenceRows(), "outbox", outbox());
    }

    private void assertTerminal(String status, String event, Intent compensation) throws Exception {
        var row = jdbc.queryForMap("""
                SELECT o.status,o.version,o.terminal_at,o.xmin::text order_tx,s.status saga_status,s.claim_token,
                    s.xmin::text saga_tx,e.xmin::text outbox_tx,e.event_id,e.event_type,e.aggregate_version,
                    e.command_id,e.payload_hash,e.payload::text payload,e.envelope::text envelope,e.occurred_at
                FROM orders o JOIN sagas s USING(order_id) JOIN outbox_events e USING(order_id) WHERE o.order_id=?
                """, order);
        assertThat(row).containsEntry("status", status).containsEntry("saga_status", "COMPLETED")
                .containsEntry("claim_token", null).containsEntry("event_type", event)
                .containsEntry("command_id", compensation.commandId()).containsEntry("aggregate_version", row.get("version"))
                .containsEntry("occurred_at", row.get("terminal_at")).containsEntry("saga_tx", row.get("order_tx"))
                .containsEntry("outbox_tx", row.get("order_tx"));
        var payload = json.readTree((String) row.get("payload"));
        var envelope = json.readTree((String) row.get("envelope"));
        assertThat(payload.path("orderId").asText()).isEqualTo(order);
        assertThat(payload.path("status").asText()).isEqualTo(status);
        assertThat(envelope.path("eventId").asText()).isEqualTo(row.get("event_id").toString());
        assertThat(envelope.path("payload")).isEqualTo(payload);
        assertThat(CanonicalJson.sha256(payload)).isEqualTo(row.get("payload_hash"));
        assertThat(outbox()).hasSize(1);
    }
}
