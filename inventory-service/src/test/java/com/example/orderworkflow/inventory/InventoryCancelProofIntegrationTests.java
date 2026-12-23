package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.inventory.repository.InventoryClosureBindings;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.OrderGateClient.AcceptedDecision;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigInteger;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Owner persistence fixtures only. No caller, stock transition or runtime Gate authority. */
@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class InventoryCancelProofIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryOperations operations;
    @Autowired InventoryRepository inventory;
    @Autowired InventoryJournalProofs proofs;
    @Autowired PlatformTransactionManager manager;
    private TransactionTemplate tx;
    private InventoryJournalProofs enqueue;
    private static final String STATUS = "CANCELLATION_RECORDED";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    @BeforeEach
    void setup() {
        tx = new TransactionTemplate(manager);
        enqueue = new InventoryJournalProofs(jdbc, true);
    }

    private CommandIdentity command(String order, String reservation) {
        return new CommandIdentity("CANCEL", order, reservation, UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), "inventory:cancel:" + order + ":v1", "a".repeat(64), "canonical-v1");
    }

    private void journal(CommandIdentity id, String status, boolean missing) {
        inventory.lockOrder(id.orderId());
        var cancelled = jdbc.queryForObject("""
                UPDATE inventory_order_guards SET cancellation_recorded=true, cancelled_at=clock_timestamp()
                WHERE order_id=? RETURNING cancelled_at
                """, java.sql.Timestamp.class, id.orderId());
        var response = JSON.objectNode().put("orderId", id.orderId()).put("idempotencyKey", id.key())
                .put("status", STATUS).put("cancelledAt", cancelled.toInstant().toString())
                .put("reservationStatus", status);
        if (!missing) response.put("reservationId", id.reservationId());
        operations.save(id, 1, null, null, STATUS, response);
    }

    private void save(InventoryJournalProofs writer, CommandIdentity id, String status) {
        writer.saveNormal(id, JSON.objectNode().put("reservationStatus", status), "trace-" + id.orderId());
    }

    private void absent(CommandIdentity id) {
        for (String table : new String[]{"inventory_operations", "inventory_order_guards"})
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE order_id=?",
                    Integer.class, id.orderId())).isZero();
        for (String table : new String[]{"inventory_journal_proof_history", "inventory_proof_versions"})
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE intent_id=?",
                    Integer.class, UUID.fromString(id.intentId()))).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_evidence_delivery WHERE correlation_id=?",
                Integer.class, "trace-" + id.orderId())).isZero();
    }

    @Test
    void nullOrdersCannotSwapEvenWithTheSameVersion() {
        var a = command("A", null);
        var b = command("B", null);
        var swapped = new CommandIdentity("CANCEL", b.orderId(), null, a.commandId(), a.intentId(),
                a.key(), a.hash(), a.hashVersion());
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            journal(a, "NOT_CREATED", false);
            journal(b, "NOT_CREATED", false);
            save(enqueue, b, "NOT_CREATED");
            save(enqueue, swapped, "NOT_CREATED");
        })).isInstanceOf(org.springframework.dao.EmptyResultDataAccessException.class);
        absent(a);
        absent(b);
        for (var id : new CommandIdentity[]{a, b}) {
            tx.executeWithoutResult(t -> {
                journal(id, "NOT_CREATED", false);
                save(enqueue, id, "NOT_CREATED");
            });
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM inventory_operations j
                    JOIN inventory_journal_proof_history p USING(operation_id)
                    JOIN inventory_proof_versions v USING(evidence_id)
                    JOIN inventory_evidence_delivery d USING(operation_id)
                    WHERE j.order_id=? AND p.cancel_order_id=j.order_id AND v.resource_id=j.order_id
                      AND p.reservation_id IS NULL AND j.response_payload->'reservationId'='null'::jsonb
                      AND v.intent_id=? AND v.command_id=? AND v.resource_version=1 AND p.resource_version=1
                      AND d.state='PENDING' AND d.next_action='POST' AND d.correlation_id=?
                    """, Integer.class, id.orderId(), UUID.fromString(id.intentId()),
                    UUID.fromString(id.commandId()), "trace-" + id.orderId())).isOne();
        }
    }

    @Test
    void missingIdAndNullWithReleasedStatusFailClosed() {
        for (boolean missing : new boolean[]{true, false}) {
            var id = command("Invalid" + missing, null);
            String status = missing ? "NOT_CREATED" : "RELEASED";
            assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
                journal(id, status, missing);
                save(enqueue, id, status);
            })).isInstanceOf(DataAccessException.class).hasRootCauseInstanceOf(java.sql.SQLException.class);
            absent(id);
        }
    }

    @Test
    void mandatoryTransactionAndQueueFailureRollBackAllWrites() {
        var id = command("Fault", null);
        assertThatThrownBy(() -> save(proofs, id, "NOT_CREATED")).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            journal(id, "NOT_CREATED", false);
            // Transaction-local DDL in this isolated database forces the last insert to fail.
            jdbc.execute("ALTER TABLE inventory_evidence_delivery ADD CONSTRAINT test_failure "
                    + "CHECK (correlation_id <> 'trace-Fault')");
            save(enqueue, id, "NOT_CREATED");
        })).isInstanceOf(DataAccessException.class).hasStackTraceContaining("test_failure");
        absent(id);
    }

    @Test
    void conflictingOlderVersionCannotHideBehindValidLatestRow() {
        var id = command("Conflict", null);
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            journal(id, "NOT_CREATED", false);
            // Deliberately inconsistent registry fixture, discarded with the failed transaction.
            jdbc.update("""
                    INSERT INTO inventory_proof_versions VALUES
                    (?,gen_random_uuid(),'CANCEL','Conflict',1,'conflict-v1'),
                    (?,?,'CANCEL','Conflict',2,'conflict-v2')
                    """, UUID.fromString(id.intentId()), UUID.fromString(id.intentId()), UUID.fromString(id.commandId()));
            save(enqueue, id, "NOT_CREATED");
        })).isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        absent(id);
    }

    @Test
    void releaseRetainsReservationStreamAndExactHistoricalHash() throws Exception {
        var id = new CommandIdentity("RELEASE", "OldOrder", "OldReservation", UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), "inventory:release:OldOrder:OldReservation:v1",
                "c".repeat(64), "canonical-v1");
        var result = JSON.objectNode().put("reservationId", id.reservationId()).put("orderId", id.orderId())
                .put("status", "RELEASED").put("releasedAt", Instant.now().toString());
        tx.executeWithoutResult(t -> {
            inventory.lockOrder(id.orderId());
            operations.save(id, 1, null, null, "RELEASED", result);
            proofs.saveNormal(id, result, "release-trace");
        });
        var intent = UUID.fromString(id.intentId());
        var commandId = UUID.fromString(id.commandId());
        var before = proofs.findExact(intent, BigInteger.ONE, "RELEASE", commandId).orElseThrow();
        assertThat(before.required("resourceId").textValue()).isEqualTo(id.reservationId());
        var expected = new InventoryClosureProjection(id, before.required("evidenceId").textValue(), BigInteger.ONE,
                Instant.parse(before.required("observedAt").textValue())).normal(result);
        assertThat(before.required("evidenceHash")).isEqualTo(expected.required("evidenceHash"));
        var cancel = command(id.reservationId(), null);
        tx.executeWithoutResult(t -> {
            journal(cancel, "NOT_CREATED", false);
            save(proofs, cancel, "NOT_CREATED");
        });
        assertThat(proofs.findExact(intent, BigInteger.ONE, "RELEASE", commandId)).contains(before);
        assertThat(jdbc.queryForList("""
                SELECT operation FROM inventory_proof_versions WHERE resource_id=? AND resource_version=1
                """, String.class, id.reservationId())).containsExactlyInAnyOrder("RELEASE", "CANCEL");
    }

    private String history(String order) {
        return jdbc.queryForObject("""
                SELECT to_jsonb(p)::text FROM inventory_journal_proof_history p WHERE cancel_order_id=?
                """, String.class, order);
    }

    private Binding closureFixture(CommandIdentity id) {
        var binding = new Binding("cl-" + id.orderId(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.fromString(id.intentId()), UUID.fromString(id.commandId()), id.orderId(), "CANCEL",
                id.orderId(), id.key(), "closure:inventory-service:CANCEL:" + id.commandId() + ":" + id.orderId() + ":v1",
                id.hash(), "b".repeat(64), id.hashVersion());
        new InventoryClosureBindings(jdbc).bindAccepted(binding);
        jdbc.update("""
                INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                    command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,hash_schema_version,
                    effect_id,closed_at)
                SELECT ?,?,order_id,operation,order_id,command_id::uuid,intent_id::uuid,payload_hash,?,1,
                    'EFFECT_FOUND',hash_schema_version,operation_id::text,clock_timestamp()
                FROM inventory_operations WHERE idempotency_key=?
                """, binding.closureId(), binding.closureKey(), binding.closureHash(), id.key());
        return binding;
    }

    @Test
    void closureWaitsForNormalCommitAndAdvancesOrderStreamWithoutChangingHistory() throws Exception {
        var id = command("WithReservation", "OtherResource");
        var pool = Executors.newSingleThreadExecutor();
        var waiter = new CompletableFuture<Integer>();
        try {
            var blocked = new CompletableFuture<Void>();
            var successor = pool.submit(() -> {
                blocked.get(15, TimeUnit.SECONDS);
                return tx.execute(t -> {
                    waiter.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    inventory.lockOrder(id.orderId());
                    var binding = closureFixture(id);
                    return proofs.saveClosureProof(binding, new AcceptedDecision(UUID.randomUUID(), "target",
                            UUID.randomUUID(), Instant.now(), 1));
                });
            });
            String original = tx.execute(t -> {
                journal(id, "RELEASED", false);
                save(proofs, id, "RELEASED");
                blocked.complete(null);
                int pid = waiter.orTimeout(10, TimeUnit.SECONDS).join();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!jdbc.queryForObject("SELECT pg_backend_pid()=ANY(pg_blocking_pids(?))", Boolean.class, pid)) {
                    if (System.nanoTime() > deadline) fail("Successor did not block on the Order guard");
                }
                return history(id.orderId());
            });
            var closure = successor.get(15, TimeUnit.SECONDS);
            assertThat(closure.required("resourceVersion").intValue()).isEqualTo(2);
            assertThat(closure.required("resourceId").textValue()).isEqualTo(id.orderId());
            assertThat(history(id.orderId())).isEqualTo(original);
            assertThat(jdbc.queryForList("""
                    SELECT resource_version::int FROM inventory_proof_versions
                    WHERE operation='CANCEL' AND resource_id=? AND intent_id=? AND command_id=?
                    ORDER BY resource_version
                    """, Integer.class, id.orderId(), UUID.fromString(id.intentId()), UUID.fromString(id.commandId())))
                    .containsExactly(1, 2);
            var row = jdbc.queryForMap("""
                    SELECT evidence_id,evidence_hash,observed_at,reservation_id FROM inventory_journal_proof_history
                    WHERE cancel_order_id=? AND resource_version=1
                    """, id.orderId());
            assertThat(row.get("reservation_id")).isEqualTo(id.reservationId());
            var expected = new InventoryClosureProjection(id, (String) row.get("evidence_id"), BigInteger.ONE,
                    ((java.sql.Timestamp) row.get("observed_at")).toInstant())
                    .normal(JSON.objectNode().put("status", STATUS).put("reservationStatus", "RELEASED"));
            assertThat(row.get("evidence_hash")).isEqualTo(expected.required("evidenceHash").textValue());
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM inventory_evidence_delivery JOIN inventory_operations USING(operation_id)
                    WHERE order_id=?
                    """, Integer.class, id.orderId())).isZero();
        } finally {
            pool.shutdownNow();
        }
    }
}
