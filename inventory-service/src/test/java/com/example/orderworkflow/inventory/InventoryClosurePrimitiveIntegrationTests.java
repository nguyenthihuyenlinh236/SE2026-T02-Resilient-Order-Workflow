package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.repository.InventoryClosures;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Commit;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Fence;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Reserve;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.OrderGateClient;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL component tests only. The fixture supplies decisions, never runtime authority. */
@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class InventoryClosurePrimitiveIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired InventoryRepository repository;
    @Autowired InventoryClosures closures;
    @Autowired InventoryForwardService forward;
    @MockitoBean OrderGateClient gate;

    private static final String K = "b".repeat(64);
    private final CommandIdentity reserve = identity("RESERVE", "reserve:ORD:v1");
    private final CommandIdentity commit = identity("COMMIT", "inventory:commit:ORD:RES:v1");

    @BeforeEach
    void seed() {
        InventoryProofFixtureReset.clear(jdbc);
        jdbc.execute("""
                TRUNCATE inventory_closure_tombstones, inventory_closure_journal, inventory_evidence_delivery,
                    inventory_journal_proof_history, inventory_operations, reservation_items, reservations,
                    inventory
                """);
        jdbc.update("DELETE FROM inventory_order_guards");
        jdbc.update("""
                INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                VALUES (?, 'SKU','STORE','Item',10)
                """, UUID.randomUUID());
    }

    private CommandIdentity identity(String op, String key) {
        return new CommandIdentity(op, "ORD", "RES", UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                key, "a".repeat(64), "canonical-v1");
    }

    private String key(CommandIdentity id) {
        return "closure:inventory-service:" + id.operation() + ":" + id.commandId() + ":RES:v1";
    }

    private Object send(CommandIdentity id, long generation) {
        var fence = new Fence("trace", UUID.randomUUID(), generation);
        if ("COMMIT".equals(id.operation())) return forward.commit(new Commit(id, "COM-1", fence));
        return forward.reserve(new Reserve(id, "c".repeat(64),
                new ReserveRequest("ORD", "RES", "STORE", List.of(new Item("SKU", 3))), fence));
    }

    private CommandIdentity prepare(boolean committing) {
        if (!committing) return reserve;
        send(reserve, 1);
        clearInvocations(gate);
        return commit;
    }

    private void underGuard(Runnable work) {
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            repository.lockOrder("ORD");
            work.run();
        });
    }

    private void journal(CommandIdentity id, String status, String effect) {
        jdbc.update("""
                INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                    command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,effect_id,closed_at,
                    hash_schema_version)
                VALUES ('C1',?,'ORD',?,'RES',?::uuid,?::uuid,?,?,2,?,?,
                    CASE WHEN ? = 'EFFECT_UNRESOLVED' THEN NULL ELSE clock_timestamp() END, 'canonical-v1')
                """, key(id), id.operation(), id.commandId(), id.intentId(), id.hash(), K, status, effect, status);
    }

    private void tombstone(CommandIdentity id, long generation) {
        jdbc.update("""
                INSERT INTO inventory_closure_tombstones
                    (closure_id,order_id,operation,command_id,resource_id,closed_generation,
                        intent_id,command_payload_hash,closure_request_hash)
                VALUES ('C1','ORD',?,?::uuid,'RES',?,?::uuid,?,?)
                """, id.operation(), id.commandId(), generation, id.intentId(), id.hash(), K);
    }

    private List<String> snapshot() {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM inventory t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_order_guards t UNION ALL
                SELECT to_jsonb(t)::text FROM reservations t UNION ALL
                SELECT to_jsonb(t)::text FROM reservation_items t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_operations t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_journal_proof_history t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_evidence_delivery t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_closure_journal t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_closure_tombstones t ORDER BY 1
                """, String.class);
    }

    // The winner must observe the other PostgreSQL backend actually waiting on its lock.
    private void awaitWaiter() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks
                    WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                    """, Boolean.class))) return;
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        } while (System.nanoTime() < deadline);
        fail("No contender waiting for the Order guard");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closureWinsBeforeForwardAndFencesOnlyCoveredGenerations(boolean committing) throws Exception {
        var id = prepare(committing);
        var executor = Executors.newSingleThreadExecutor();
        var loser = new AtomicReference<Future<?>>();
        try {
            underGuard(() -> {
                // Explicit NO_EFFECT fixture precondition, never inferred from absence.
                journal(id, "NO_EFFECT", null);
                tombstone(id, 2);
                loser.set(executor.submit(() -> send(id, 2)));
                awaitWaiter();
            });
            assertThatThrownBy(() -> loser.get().get(10, TimeUnit.SECONDS))
                    .cause().isInstanceOfSatisfying(InventoryException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("STALE_GENERATION");
                    });
        } finally {
            executor.shutdownNow();
        }
        var before = snapshot();
        var observation = closures.find("C1", id, K).orElseThrow();
        assertThat(observation.closure().closureRequestHash()).isEqualTo(K);
        assertThat(observation.tombstone()).isEqualTo(new InventoryClosures.Tombstone(
                id.intentId(), id.commandId(), null, "RES", id.hash(), 2));
        assertThat(observation.snapshot().closedAt()).isNotNull();
        assertThat(closures.find("C1", id, K)).contains(observation);
        assertThatThrownBy(() -> closures.find("C1", id, "d".repeat(64)))
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        assertThatThrownBy(() -> send(id, 1)).isInstanceOf(InventoryException.class);
        var changedHash = new CommandIdentity(id.operation(), id.orderId(), id.reservationId(),
                id.commandId(), id.intentId(), id.key(), "e".repeat(64), id.hashVersion());
        assertThatThrownBy(() -> send(changedHash, 3)).isInstanceOfSatisfying(InventoryException.class,
                e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class))
                .isEqualTo(committing ? 1 : 0);
        assertThat(jdbc.queryForObject("SELECT sold_quantity FROM inventory", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT reserved_quantity FROM inventory", Integer.class))
                .isEqualTo(committing ? 3 : 0);
        verifyNoInteractions(gate);
        // Higher generation must still pass the ordinary Gate.
        doThrow(new InventoryException(409, "GATE_DENIED", "fixture")).when(gate).requireAccepted(any(), any());
        assertThatThrownBy(() -> send(id, 3)).isInstanceOfSatisfying(InventoryException.class,
                e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
        verify(gate).requireAccepted(any(), any());
        assertThat(snapshot()).isEqualTo(before);
        underGuard(() -> closures.requireOpen(identity(id.operation(), id.key()), 1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void forwardWinsAndClosureReadsCommittedJournalAndProof(boolean committing) throws Exception {
        var id = prepare(committing);
        var executor = Executors.newSingleThreadExecutor();
        var waiter = new AtomicReference<Future<?>>();
        try {
            doAnswer(call -> {
                waiter.set(executor.submit(() -> underGuard(() -> {
                    String effect = jdbc.queryForObject("""
                            SELECT coalesce(o.commit_id, o.reservation_id) FROM inventory_operations o
                            JOIN inventory_journal_proof_history p USING(operation_id)
                            WHERE o.command_id = ? AND o.intent_id = ? AND o.payload_hash = ?
                            AND o.operation = ? AND o.status = ?
                            """, String.class, id.commandId(), id.intentId(), id.hash(), id.operation(),
                            committing ? "COMMITTED" : "RESERVED");
                    journal(id, "EFFECT_FOUND", effect);
                })));
                awaitWaiter();
                return null;
            }).when(gate).requireAccepted(any(), any());
            var result = send(id, 1);
            waiter.get().get(10, TimeUnit.SECONDS);
            var found = closures.find("C1", id, K).orElseThrow();
            assertThat(found.snapshot().status()).isEqualTo("EFFECT_FOUND");
            assertThat(found.snapshot().effectId()).isEqualTo(committing ? "COM-1" : "RES");
            assertThat(found.tombstone()).isNull();
            assertThat(jdbc.queryForObject("SELECT reserved_quantity + sold_quantity FROM inventory", Integer.class))
                    .isEqualTo(3);
            var before = snapshot();
            assertThat(send(id, 2)).isEqualTo(result);
            verify(gate).requireAccepted(any(), any());
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cancelClosureUsesOrderResourceWithoutCancellingTheOrderOrClosingReserve() {
        underGuard(() -> {
            jdbc.update("""
                    INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                        command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,closed_at,hash_schema_version)
                    VALUES ('C1',?,'ORD','CANCEL','ORD',?::uuid,?::uuid,?,?,1,'NO_EFFECT',clock_timestamp(),'canonical-v1')
                    """, "closure:inventory-service:CANCEL:" + reserve.commandId() + ":ORD:v1",
                    reserve.commandId(), reserve.intentId(), reserve.hash(), K);
            jdbc.update("""
                    INSERT INTO inventory_closure_tombstones
                        (closure_id,order_id,operation,command_id,resource_id,closed_generation,
                        intent_id,command_payload_hash,closure_request_hash)
                    VALUES ('C1','ORD','CANCEL',?::uuid,'ORD',1,?::uuid,?,?)
                    """, reserve.commandId(), reserve.intentId(), reserve.hash(), K);
        });
        var cancel = new CommandIdentity("CANCEL", "ORD", null, reserve.commandId(), reserve.intentId(),
                "inventory:cancel:ORD:v1", reserve.hash(), "canonical-v1");
        var observed = closures.find("C1", cancel, K).orElseThrow();
        assertThat(observed.resourceId()).isEqualTo("ORD");
        assertThat(observed.tombstone().attemptId()).isNull();
        assertThat(repository.cancelled("ORD")).isFalse();
        send(reserve, 1);
        verify(gate).requireAccepted(any(), any());
        assertThat(jdbc.queryForObject("SELECT reserved_quantity FROM inventory", Integer.class)).isEqualTo(3);
    }

    @Test
    void unresolvedRemainsQueryableUntilExplicitFinalDecisionUnderGuard() {
        assertThat(closures.find("C1", reserve, K)).isEmpty();
        underGuard(() -> journal(reserve, "EFFECT_UNRESOLVED", null));
        var pending = closures.find("C1", reserve, K).orElseThrow();
        assertThat(pending.snapshot().status()).isEqualTo("EFFECT_UNRESOLVED");
        assertThat(pending.snapshot().closedAt()).isNull();
        assertThat(pending.tombstone()).isNull();
        var created = jdbc.queryForObject("SELECT created_at FROM inventory_closure_journal", java.sql.Timestamp.class);
        assertThat(created).isNotNull();
        underGuard(() -> closures.requireOpen(reserve, 1));
        assertSqlFailure("23503", () -> underGuard(() -> tombstone(reserve, 2)));
        assertSqlFailure("P0001", () -> jdbc.update("""
                UPDATE inventory_closure_journal SET status='NO_EFFECT', closed_at=now(), generation=1
                """));
        // New fixture decision after resolution, not inferred from a timeout or a 404.
        underGuard(() -> {
            jdbc.update("UPDATE inventory_closure_journal SET status='NO_EFFECT', closed_at=now(), generation=3");
            tombstone(reserve, 3);
        });
        assertThat(jdbc.queryForObject("SELECT prior_unresolved->>'status' FROM inventory_closure_journal",
                String.class)).isEqualTo("EFFECT_UNRESOLVED");
        var saved = closures.find("C1", reserve, K).orElseThrow();
        assertThat(jdbc.queryForObject("""
                SELECT created_at=? AND updated_at>=created_at AND hash_schema_version='canonical-v1'
                  AND prior_unresolved->'response_snapshot'->>'status'='EFFECT_UNRESOLVED'
                  AND response_snapshot->>'status'='NO_EFFECT'
                  AND response_snapshot->>'closureId'='C1'
                  AND response_snapshot->'effectId'='null'::jsonb
                  AND response_snapshot->'reasonCode'='null'::jsonb
                  AND (response_snapshot->>'closedAt')::timestamptz=closed_at
                FROM inventory_closure_journal
                """, Boolean.class, created)).isTrue();
        assertThat(saved.tombstone().closedGeneration()).isEqualTo(3);
        assertSqlFailure("P0001", () -> jdbc.update("UPDATE inventory_closure_journal SET generation=4"));
        assertSqlFailure("P0001", () -> jdbc.update("DELETE FROM inventory_closure_tombstones"));
        assertThat(closures.find("C1", reserve, K)).contains(saved);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalProjectionKeepsOriginalBindingAfterNewerGenerationIsDenied(boolean committing) throws Exception {
        var original = prepare(committing);
        underGuard(() -> {
            journal(original, "NO_EFFECT", null);
            tombstone(original, 2);
        });
        var before = snapshot();
        var saved = closures.find("C1", original, K).orElseThrow();
        // Supplied proof coordinates only. Neither a version allocator nor an Order grant.
        var projection = new InventoryClosureProjection(original, "EVID-C1", BigInteger.ONE,
                saved.snapshot().closedAt());
        var proof = projection.closure(saved);
        assertThat(proof.path("commandKey").asText()).isEqualTo(original.key());
        assertThat(proof.path("intentId").asText()).isEqualTo(original.intentId());
        assertThat(proof.path("commandId").asText()).isEqualTo(original.commandId());
        assertThat(proof.path("commandPayloadHash").asText()).isEqualTo(original.hash());
        assertThat(proof.at("/closure/closureKey").asText()).isEqualTo(key(original));
        assertThat(proof.at("/closure/closureRequestHash").asText()).isEqualTo(K);
        assertThat(proof.at("/closure/generation").asLong()).isEqualTo(2);
        assertThat(proof.at("/tombstone/closedGeneration").asLong()).isEqualTo(2);
        assertThat(proof.path("resourceVersion").asInt()).isOne();
        verifyNoInteractions(gate);

        doThrow(new InventoryException(409, "GATE_DENIED", "fixture")).when(gate).requireAccepted(any(), any());
        assertThatThrownBy(() -> send(original, 3)).isInstanceOfSatisfying(InventoryException.class,
                e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
        var replay = closures.find("C1", original, K).orElseThrow();
        assertThat(replay).isEqualTo(saved);
        assertThat(projection.closure(replay)).isEqualTo(proof);

        var other = identity(original.operation(), original.key());
        assertThatThrownBy(() -> closures.find("C1", other, K))
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        var rebound = new InventoryClosureProjection(other, "EVID-C1", BigInteger.ONE, saved.snapshot().closedAt());
        assertThatThrownBy(() -> rebound.closure(replay)).isInstanceOf(IllegalArgumentException.class);
        verify(gate, only()).requireAccepted(any(), any());
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void tombstoneAndReplayRequireExactOriginalIntentAndHash() {
        var wrongIntent = new CommandIdentity("RESERVE", "ORD", "RES", reserve.commandId(),
                UUID.randomUUID().toString(), reserve.key(), reserve.hash(), reserve.hashVersion());
        var wrongHash = new CommandIdentity("RESERVE", "ORD", "RES", reserve.commandId(),
                reserve.intentId(), reserve.key(), "d".repeat(64), reserve.hashVersion());
        var before = snapshot();
        for (var wrong : List.of(wrongIntent, wrongHash)) {
            assertSqlFailure("23503", () -> underGuard(() -> {
                journal(reserve, "NO_EFFECT", null);
                tombstone(wrong, 2);
            }));
            assertThat(snapshot()).isEqualTo(before);
        }
        underGuard(() -> {
            journal(reserve, "NO_EFFECT", null);
            tombstone(reserve, 2);
        });
        var committed = snapshot();
        for (var wrong : List.of(wrongIntent, wrongHash)) {
            assertThatThrownBy(() -> closures.find("C1", wrong, K))
                    .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        }
        assertThat(snapshot()).isEqualTo(committed);
        verifyNoInteractions(gate);
    }

    @Test
    void noEffectAndMatchingTombstoneAreAtomicEvenOnFailure() {
        var before = snapshot();
        assertSqlFailure("23503", () -> underGuard(() -> {
            journal(reserve, "NO_EFFECT", null);
            jdbc.execute("SET CONSTRAINTS inventory_no_effect_requires_tombstone IMMEDIATE");
        }));
        assertSqlFailure("23503", () -> underGuard(() -> {
            journal(reserve, "NO_EFFECT", null);
            tombstone(reserve, 3);
        }));
        assertSqlFailure("23505", () -> underGuard(() -> {
            journal(reserve, "NO_EFFECT", null);
            tombstone(reserve, 2);
            tombstone(reserve, 2);
        }));
        assertThat(snapshot()).isEqualTo(before);
        assertThat(closures.find("C1", reserve, K)).isEmpty();
        verifyNoInteractions(gate);
    }

    private static void assertSqlFailure(String state, Runnable work) {
        assertThatThrownBy(work::run).rootCause().isInstanceOfSatisfying(SQLException.class,
                error -> assertThat(error.getSQLState()).isEqualTo(state));
    }
}
