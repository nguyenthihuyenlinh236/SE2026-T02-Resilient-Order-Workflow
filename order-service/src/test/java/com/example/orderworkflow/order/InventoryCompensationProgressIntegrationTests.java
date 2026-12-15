package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.service.CompensationIntentCoordinator;
import com.example.orderworkflow.order.service.InventoryCompensationProgress;
import com.example.orderworkflow.order.service.OrderException;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class InventoryCompensationProgressIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String INVENTORY = "inventory-service";
    private static final String TIME = "2026-12-15T00:00:00Z";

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
    @Autowired CompensationIntentCoordinator coordinator;
    @Autowired OrderEvidenceIntake intake;
    @Autowired InventoryCompensationProgress progress;
    @Autowired PlatformTransactionManager transactions;

    private final String order = "ord-" + UUID.randomUUID();
    private final String reservation = "res-" + order;
    private final String commitId = "commit-" + order;
    private final UUID saga = UUID.randomUUID();
    private Claim claim;
    private Intent command;

    private void prepare(String operation, boolean failure) throws Exception {
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                    reservation_id,correlation_id,created_at,updated_at,expire_at,status)
                VALUES (?,'customer','client','store',100.00,'VND',?,?,
                    clock_timestamp()-interval '15 minutes',clock_timestamp(),clock_timestamp(),?)
                """, order, reservation, order, failure ? "COMPENSATING" : "EXPIRING");
        jdbc.update("INSERT INTO sagas(saga_id,order_id,status,branch) VALUES (?,?,'COMPENSATING',?)",
                saga, order, failure ? "FAILURE" : "EXPIRY");
        claim = persistence.initialClaim(order, Duration.ofSeconds(60)).orElseThrow();
        var reserve = forward("RESERVE");
        if (!"CANCEL".equals(operation)) {
            accept(reserve, "RESERVED", json.createObjectNode().put("reservationId", reservation)
                    .put("orderId", order).put("status", "RESERVED").put("reservedAt", TIME).putNull("reasonCode"));
            machine.recordReservation(order, claim.token(), claim.generation(), "RESERVED", true, null);
        }
        if ("UNDO_COMMIT".equals(operation)) {
            UUID committed = accept(forward("COMMIT"), "COMMITTED", json.createObjectNode().put("commitId", commitId));
            assertThat(machine.applyReservationEvidence(order, claim.token(), claim.generation(), committed)).isTrue();
        }
        command = coordinator.materialize(order, claim.token(), claim.generation()).createdIntent();
        assertThat(command.operation()).isEqualTo(operation);
        dispatched(command);
        for (String type : List.of("RESERVE_CLOSURE", "COMMIT_CLOSURE")) {
            jdbc.update("""
                    INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id)
                    VALUES (gen_random_uuid(),?,?,?,'inventory-service',?)
                    """, saga, order, type, reservation);
        }
    }

    private Intent forward(String operation) {
        UUID id = UUID.randomUUID();
        var body = json.createObjectNode().put("operation", operation).put("orderId", order)
                .put("reservationId", reservation).put("intentId", id.toString());
        String key;
        if ("COMMIT".equals(operation)) {
            body.put("commitId", commitId);
            key = "inventory:commit:" + order + ":" + reservation + ":v1";
        } else {
            body.put("storeId", "store").putArray("items").addObject().put("sku", "SKU").put("quantity", 1);
            key = "reserve:" + order + ":v1";
        }
        var intent = new Intent(id, operation, UUID.randomUUID(), key, CanonicalJson.encode(body),
                CanonicalJson.sha256(body), "canonical-v1");
        assertThat(persistence.insertIntent(order, claim.token(), claim.generation(), intent)).isTrue();
        dispatched(intent);
        return intent;
    }

    // Historical fixture only. The operation under test cannot start a SEND or call a destination.
    private void dispatched(Intent intent) {
        jdbc.update("""
                UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_generation=issued_generation,
                    dispatch_authorized_at=clock_timestamp() WHERE intent_id=?
                """, intent.id());
        jdbc.update("UPDATE saga_steps SET attempt_count=1 WHERE intent_id=?", intent.id());
        jdbc.update("""
                INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,started_at)
                SELECT gen_random_uuid(),step_id,'SEND',1,i.dispatch_authorized_at
                FROM saga_steps st JOIN saga_intents i USING(intent_id) WHERE i.intent_id=?
                """, intent.id());
    }

    private ObjectNode result(String status) throws Exception {
        return switch (command.operation()) {
            case "CANCEL" -> json.createObjectNode().put("reservationStatus", status);
            case "RELEASE" -> json.createObjectNode().put("reservationId", reservation)
                    .put("orderId", order).put("status", "RELEASED").put("releasedAt", TIME);
            case "UNDO_COMMIT" -> json.createObjectNode().put("commitId", commitId)
                    .put("undoId", json.readTree(command.payload()).required("undoId").asText());
            default -> throw new AssertionError(command.operation());
        };
    }

    private UUID accepted(String status) throws Exception {
        return accept(command, "CANCEL".equals(command.operation()) ? "CANCELLATION_RECORDED" : "RELEASED", result(status));
    }

    private UUID accept(Intent intent, String status, ObjectNode result) throws Exception {
        String wireId = UUID.randomUUID().toString();
        String operation = intent.operation();
        var envelope = json.createObjectNode().put("sourceService", INVENTORY).put("operation", operation)
                .put("orderId", order).put("commandId", intent.commandId().toString())
                .put("intentId", intent.id().toString()).putNull("attemptId")
                .put("resourceId", "CANCEL".equals(operation) ? order : reservation)
                .put("resourceVersion", 1).put("evidenceId", wireId).put("observedAt", TIME)
                .put("commandPayloadHash", intent.hash()).putNull("amount").putNull("currency")
                .putNull("reasonCode").put("status", status);
        envelope.put("evidenceHash", CanonicalJson.sha256(envelope));
        // Simulate only the API14 §13.4 owner journal response. Exercise the real HTTP proof verifier.
        var journal = envelope.deepCopy().put("commandKey", intent.key()).putNull("closure").putNull("tombstone");
        journal.set("result", result);
        byte[] proof = json.writeValueAsBytes(journal);
        var receipt = intake.intakeHttp(INVENTORY, "evidence:" + INVENTORY + ":" + operation + ":" + wireId + ":v1",
                intent.commandId().toString(), json.writeValueAsBytes(envelope), facts -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return proof;
                });
        assertThat(receipt.disposition()).isEqualTo(OrderEvidenceIntake.Disposition.ACCEPTED);
        return jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE order_id=? "
                + "AND payload->'_envelope'->>'evidenceId'=?", UUID.class, order, wireId);
    }

    private boolean advance(UUID evidence) {
        return progress.advance(order, claim.token(), claim.generation(), evidence);
    }

    private Map<String, Object> projection() {
        return jdbc.queryForMap("""
                SELECT o.reservation_status,o.reservation_verified,o.unknown_operation,o.version,o.updated_at,
                    o.xmin::text AS order_tx,b.status,b.closed_at,b.xmin::text AS obligation_tx
                FROM orders o JOIN saga_obligations b USING(order_id) WHERE o.order_id=? AND b.type=?
                """, order, "INVENTORY_" + command.operation());
    }

    private List<String> otherState() {
        return jdbc.queryForList("""
                SELECT (to_jsonb(t)-ARRAY['reservation_status','reservation_verified','unknown_operation',
                    'version','updated_at'])::text FROM orders t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_obligations t WHERE t.type<>?
                UNION ALL SELECT to_jsonb(t)::text FROM payment_attempts t
                UNION ALL SELECT to_jsonb(t)::text FROM payment_obligations t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_intents t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_steps t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_attempts t
                UNION ALL SELECT to_jsonb(t)::text FROM sagas t
                UNION ALL SELECT to_jsonb(t)::text FROM verified_evidence t
                UNION ALL SELECT to_jsonb(t)::text FROM outbox_events t
                UNION ALL SELECT to_jsonb(t)::text FROM gate_invocations t ORDER BY 1
                """, String.class, "INVENTORY_" + command.operation());
    }

    @ParameterizedTest
    @CsvSource({"CANCEL,NOT_CREATED,false", "CANCEL,REJECTED,true", "CANCEL,RELEASED,false",
            "RELEASE,RELEASED,true", "UNDO_COMMIT,RELEASED,false"})
    void concurrentApplicationAndReplayOnlyChangeTheMatchingPair(String operation, String status, boolean failure)
            throws Exception {
        prepare(operation, failure);
        UUID evidence = accepted(status);
        var before = projection();
        var other = otherState();
        assertThat(before).containsEntry("status", "OPEN");
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            Callable<Boolean> call = () -> {
                ready.countDown();
                start.await();
                return advance(evidence);
            };
            var first = pool.submit(call);
            var second = pool.submit(call);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        var after = projection();
        assertThat(after).containsEntry("reservation_status", status).containsEntry("reservation_verified", true)
                .containsEntry("version", (Long) before.get("version") + 1).containsEntry("status", "CLOSED")
                .containsEntry("order_tx", after.get("obligation_tx"));
        assertThat(advance(evidence)).isTrue();
        assertThat(projection()).isEqualTo(after);
        assertThat(otherState()).isEqualTo(other);
    }

    @Test
    void priorUndoProjectionOnlyClosesTheOpenObligationAfterRevalidation() throws Exception {
        prepare("UNDO_COMMIT", false);
        var evidence = accepted("RELEASED");
        assertThat(machine.applyReservationEvidence(order, claim.token(), claim.generation(), evidence)).isTrue();
        var projected = projection();
        assertThat(projected).containsEntry("reservation_status", "RELEASED").containsEntry("status", "OPEN");
        assertThat(advance(UUID.randomUUID())).isFalse();
        assertThat(projection()).isEqualTo(projected);
        assertThat(advance(evidence)).isTrue();
        assertThat(projection()).containsEntry("status", "CLOSED").containsEntry("version", projected.get("version"))
                .containsEntry("order_tx", projected.get("order_tx")).containsEntry("updated_at", projected.get("updated_at"));
    }

    @Test
    void ownerProofMustMatchBothCommitAndUndoIds() throws Exception {
        prepare("UNDO_COMMIT", true);
        for (String field : List.of("commitId", "undoId")) {
            var wrong = result("RELEASED").put(field, "wrong");
            assertThatThrownBy(() -> accept(command, "RELEASED", wrong)).isInstanceOf(OrderException.class);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE intent_id=?",
                Integer.class, command.id())).isZero();
        var evidence = accepted("RELEASED");
        // Even a consistent edit to both request copies must fail the original command hash.
        for (String table : List.of("saga_intents", "saga_steps")) {
            jdbc.update("UPDATE " + table + " SET request_payload=request_payload||jsonb_build_object('undoId','other'),"
                    + "saga_payload=saga_payload||jsonb_build_object('undoId','other') WHERE intent_id=?", command.id());
        }
        rejected(evidence);
    }

    @Test
    void rejectsCallerTransactionAndFencesOldWorkerButAcceptsSuccessor() throws Exception {
        prepare("RELEASE", false);
        var evidence = accepted("RELEASED");
        var before = projection();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(tx -> advance(evidence)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ambient");
        assertThat(progress.advance(order, UUID.randomUUID(), claim.generation(), evidence)).isFalse();
        assertThat(progress.advance(order, claim.token(), claim.generation() - 1, evidence)).isFalse();
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE saga_id=?
                """, saga);
        assertThat(advance(evidence)).isFalse();
        var successor = persistence.takeoverExpiredLease(order, claim.generation(), Duration.ofSeconds(60)).orElseThrow();
        assertThat(advance(evidence)).isFalse();
        assertThat(projection()).isEqualTo(before);
        assertThat(progress.advance(order, successor.token(), successor.generation(), evidence)).isTrue();
        assertThat(advance(evidence)).isFalse();
    }

    @Test
    void projectionErrorRollsBackTheAlreadyAttemptedClosure() throws Exception {
        prepare("CANCEL", false);
        var evidence = accepted("REJECTED");
        var before = projection();
        jdbc.execute("ALTER TABLE orders ADD CONSTRAINT reject_projection CHECK (NOT reservation_verified) NOT VALID");
        try {
            assertThatThrownBy(() -> advance(evidence)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                    .hasMessageContaining("reject_projection");
            assertThat(projection()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE orders DROP CONSTRAINT reject_projection");
        }
        assertThat(advance(evidence)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCEL", "RELEASE", "UNDO_COMMIT"})
    void onlyClearsUnknownForTheMatchingOperation(String op) throws Exception {
        prepare(op, false);
        var evidence = accepted("RELEASED");
        jdbc.update("UPDATE orders SET reservation_status='UNKNOWN',reservation_verified=false,"
                + "unknown_operation='CLOSURE' WHERE order_id=?", order);
        rejected(evidence);
        jdbc.update("UPDATE orders SET unknown_operation=? WHERE order_id=?", op, order);
        assertThat(advance(evidence)).isTrue();
        assertThat(projection()).containsEntry("reservation_status", "RELEASED").containsEntry("unknown_operation", null);
    }

    @ParameterizedTest
    @CsvSource({"CANCEL,committed", "CANCEL,verified", "CANCEL,invalidResult", "RELEASE,commitPending",
            "RELEASE,commitFinal", "RELEASE,noReserve", "UNDO_COMMIT,noCommit", "UNDO_COMMIT,wrongCommit",
            "RELEASE,capturePending", "CANCEL,stepHash", "RELEASE,noSend", "CANCEL,hash", "RELEASE,resource",
            "CANCEL,source", "CANCEL,financial", "RELEASE,wrongOwner", "RELEASE,extraObligation",
            "CANCEL,extraIntent", "RELEASE,conflict", "UNDO_COMMIT,closed", "CANCEL,recovery", "CANCEL,late",
            "CANCEL,wrongBranch", "UNDO_COMMIT,command", "RELEASE,replayConflict",
            "UNDO_COMMIT,originalCommit", "CANCEL,envelope"})
    void rejectsIncompleteOrConflictingState(String operation, String fault) throws Exception {
        prepare(operation, false);
        var evidence = accepted("RELEASED");
        switch (fault) {
            case "committed" -> jdbc.update("UPDATE orders SET reservation_status='COMMITTED',reservation_verified=true WHERE order_id=?", order);
            case "verified" -> jdbc.update("UPDATE orders SET reservation_status='REJECTED',reservation_verified=true WHERE order_id=?", order);
            case "invalidResult" -> jdbc.update("UPDATE verified_evidence SET payload=payload||jsonb_build_object('reservationStatus','RESERVED') WHERE evidence_id=?", evidence);
            case "commitPending" -> forward("COMMIT");
            case "commitFinal" -> accept(forward("COMMIT"), "COMMITTED", json.createObjectNode().put("commitId", commitId));
            case "noReserve", "noCommit" -> jdbc.update("DELETE FROM verified_evidence WHERE order_id=? AND operation=?",
                    order, "noReserve".equals(fault) ? "RESERVE" : "COMMIT");
            case "originalCommit" -> jdbc.update("""
                    UPDATE saga_intents SET request_payload=request_payload||jsonb_build_object('commitId','other')
                    WHERE saga_id=? AND operation='COMMIT'
                    """, saga);
            case "envelope" -> jdbc.update("""
                    UPDATE verified_evidence SET payload=jsonb_set(payload,'{_envelope,resourceId}',to_jsonb('other'::text))
                    WHERE evidence_id=?
                    """, evidence);
            case "wrongCommit" -> jdbc.update("UPDATE verified_evidence SET payload=payload||jsonb_build_object('commitId','different') WHERE order_id=? AND operation='COMMIT'", order);
            case "capturePending" -> jdbc.update("UPDATE orders SET capture_status='UNKNOWN' WHERE order_id=?", order);
            case "stepHash" -> jdbc.update("UPDATE saga_steps SET payload_hash=? WHERE intent_id=?", "a".repeat(64), command.id());
            case "noSend" -> jdbc.update("DELETE FROM saga_attempts WHERE step_id IN (SELECT step_id FROM saga_steps WHERE intent_id=?)", command.id());
            case "hash" -> jdbc.update("UPDATE verified_evidence SET command_payload_hash=? WHERE evidence_id=?", "b".repeat(64), evidence);
            case "command" -> jdbc.update("UPDATE verified_evidence SET command_id=gen_random_uuid() WHERE evidence_id=?", evidence);
            case "resource" -> jdbc.update("UPDATE verified_evidence SET resource_id='wrong' WHERE evidence_id=?", evidence);
            case "source" -> jdbc.update("UPDATE verified_evidence SET source_service='payment-service' WHERE evidence_id=?", evidence);
            case "financial" -> jdbc.update("UPDATE verified_evidence SET amount=100,currency='VND' WHERE evidence_id=?", evidence);
            case "wrongOwner" -> jdbc.update("UPDATE saga_obligations SET owner_service='payment-service' WHERE order_id=? AND type='INVENTORY_RELEASE'", order);
            case "extraObligation" -> jdbc.update("""
                    INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id)
                    VALUES (gen_random_uuid(),?,?,'INVENTORY_CANCEL','inventory-service',?)
                    """, saga, order, order);
            case "extraIntent" -> {
                var duplicate = new Intent(UUID.randomUUID(), "CANCEL", UUID.randomUUID(), "other-" + order,
                        command.payload(), command.hash(), command.hashVersion());
                assertThat(persistence.insertIntent(order, claim.token(), claim.generation(), duplicate)).isTrue();
            }
            case "conflict" -> jdbc.update("""
                    INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                        intent_id,status,payload,payload_hash,hash_schema_version,observed_at,command_id,
                        command_payload_hash,evidence_hash,resource_id,received_at)
                    SELECT gen_random_uuid(),order_id,source_service,'CANCEL',order_id,'2',intent_id,
                        'CANCELLATION_RECORDED','{}',payload_hash,hash_schema_version,observed_at,command_id,
                        command_payload_hash,evidence_hash,order_id,received_at FROM verified_evidence WHERE evidence_id=?
                    """, evidence);
            case "closed" -> jdbc.update("UPDATE saga_obligations SET status='CLOSED',closed_at=clock_timestamp() WHERE order_id=? AND type='INVENTORY_UNDO_COMMIT'", order);
            case "recovery" -> jdbc.update("UPDATE sagas SET status='COMPENSATION_FAILED' WHERE saga_id=?", saga);
            case "late" -> jdbc.update("UPDATE sagas SET branch='LATE_REFUND' WHERE saga_id=?", saga);
            case "wrongBranch" -> jdbc.update("UPDATE sagas SET branch='FAILURE' WHERE saga_id=?", saga);
            case "replayConflict" -> {
                assertThat(advance(evidence)).isTrue();
                jdbc.update("UPDATE orders SET reservation_status='RESERVED' WHERE order_id=?", order);
            }
            default -> throw new AssertionError(fault);
        }
        rejected(evidence);
    }

    private void rejected(UUID evidence) {
        var before = projection();
        var other = otherState();
        assertThat(advance(evidence)).isFalse();
        assertThat(projection()).isEqualTo(before);
        assertThat(otherState()).isEqualTo(other);
    }
}
