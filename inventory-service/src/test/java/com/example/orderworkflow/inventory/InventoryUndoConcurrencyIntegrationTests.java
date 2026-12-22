package com.example.orderworkflow.inventory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.service.InventoryCommitService;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryService;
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

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real PostgreSQL contention at the domain boundary. Compensation authority is test-only. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", "spring.sql.init.mode=never", "management.health.rabbit.enabled=false",
        "INVENTORY_INTERNAL_ORDER_TOKEN=order_service_test_token_012345678901234567890"})
class InventoryUndoConcurrencyIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired InventoryService inventory;
    @Autowired InventoryCommitService commits;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoBean InventoryCommitService.EffectAuthority authority;

    @ParameterizedTest
    @ValueSource(strings = {"expiry", "different reason"})
    void waitingUndoReplaysOrConflictsWithoutReturningStockTwice(String secondReason) throws Exception {
        resetFixture();
        jdbc.update("INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)"
                + " VALUES (?, 'A', 'STORE', 'A', 10)", UUID.randomUUID());
        inventory.reserve(new ReserveRequest("ORD-53", "RES-53", "STORE", List.of(new Item("A", 3))),
                "reserve:ORD-53:v1");
        var commit = commitCommand("CMD-COMMIT");
        commits.commit(commit, "COMMIT-53");
        assertThat(inventory.stock("STORE", "A").availableQuantity()).isEqualTo(7);

        var first = undoCommand("COMMIT-53", "expiry");
        var second = undoCommand("COMMIT-53", secondReason);
        record Pending(InventoryCommitService.UndoResult winner, String snapshot,
                java.util.concurrent.Future<InventoryCommitService.UndoResult> waiter) {}
        var tx = new TransactionTemplate(transactionManager);
        var pid = new CompletableFuture<Integer>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = tx.execute(ignored -> {
                var winner = commits.undo(first, "COMMIT-53", "UNDO-53", "expiry");
                assertThat(winner.status()).isEqualTo("RELEASED");
                String afterWinner = snapshot();
                var waiter = executor.submit(() -> tx.execute(other -> {
                    pid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return commits.undo(second, "COMMIT-53", "UNDO-53", secondReason);
                }));
                awaitGuardWait(pid.orTimeout(10, TimeUnit.SECONDS).join());
                return new Pending(winner, afterWinner, waiter);
            });
            // The first transaction has committed. The blocked caller must now see its journal.
            if ("expiry".equals(secondReason)) {
                assertThat(pending.waiter().get(15, TimeUnit.SECONDS)).isEqualTo(pending.winner());
            } else {
                assertThatThrownBy(() -> pending.waiter().get(15, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .cause().isInstanceOfSatisfying(InventoryException.class, error -> {
                            assertThat(error.status()).isEqualTo(409);
                            assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                        });
            }
            assertThat(snapshot()).isEqualTo(pending.snapshot());
        } finally {
            executor.shutdownNow();
        }
        assertThat(inventory.stock("STORE", "A").availableQuantity()).isEqualTo(10);
        assertThat(inventory.stock("STORE", "A").reservedQuantity()).isZero();
        assertThat(jdbc.queryForObject("SELECT sold_quantity FROM inventory", Integer.class)).isZero();
        assertThat(inventory.reservation("RES-53").status()).isEqualTo("RELEASED");
        assertThat(jdbc.queryForList("SELECT operation FROM inventory_operations", String.class))
                .containsExactlyInAnyOrder("RESERVE", "COMMIT", "UNDO_COMMIT");
        verify(authority).require("COMMIT", commit);
        verify(authority).require("UNDO_COMMIT", first);
        verifyNoMoreInteractions(authority);
    }

    private void resetFixture() {
        // V011 adds two mutually referencing tables, with the journal also referencing the Order guard.
        boolean hasClosure = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT to_regclass('inventory_closure_journal') IS NOT NULL", Boolean.class));
        String closureTables = hasClosure ? "inventory_closure_tombstones, inventory_closure_journal, " : "";
        InventoryProofFixtureReset.clear(jdbc);
        jdbc.execute("TRUNCATE " + closureTables
                + "inventory_evidence_delivery, inventory_journal_proof_history, inventory_operations,"
                + " reservation_items, reservations, inventory");
        jdbc.update("DELETE FROM inventory_order_guards");
    }

    private String snapshot() {
        return jdbc.queryForObject("""
                SELECT jsonb_build_array(
                    (SELECT to_jsonb(i) FROM inventory i),
                    (SELECT to_jsonb(r) FROM reservations r),
                    (SELECT jsonb_agg(to_jsonb(o) ORDER BY idempotency_key) FROM inventory_operations o)
                )::text
                """, String.class);
    }

    private void awaitGuardWait(int competitorPid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))",
                    Boolean.class, competitorPid))) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        } while (System.nanoTime() < deadline);
        fail("Competing transaction did not wait for the Order guard");
    }

    private static InventoryCommitService.Command commitCommand(String commandId) {
        String preimage = """
                {"commitId":"COMMIT-53","intentId":"INTENT-COMMIT","operation":"COMMIT","orderId":"ORD-53","reservationId":"RES-53"}
                """.strip();
        return new InventoryCommitService.Command("ORD-53", "RES-53", commandId, "trace:53", "INTENT-COMMIT",
                "claim-1", 1, hashFixture(preimage), "inventory:commit:ORD-53:RES-53:v1");
    }

    private static InventoryCommitService.Command undoCommand(String commitId, String reason) {
        String preimage = """
                {"commitId":"%s","intentId":"INTENT-UNDO","operation":"UNDO_COMMIT","orderId":"ORD-53","reason":"%s","reservationId":"RES-53","undoId":"UNDO-53"}
                """.formatted(commitId, reason).strip();
        return new InventoryCommitService.Command("ORD-53", "RES-53", "CMD-UNDO", "trace:53", "INTENT-UNDO",
                "claim-2", 2, hashFixture(preimage), "inventory:undo-commit:ORD-53:RES-53:" + commitId + ":v1");
    }

    private static String hashFixture(String preimage) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(preimage.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
