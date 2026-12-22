package com.example.orderworkflow.inventory;

import java.util.List;
import java.util.UUID;




import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.service.InventoryCommitService;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryService;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryClosures;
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

/** Committed Undo replay after simulated response loss. Compensation authority is test-only. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", "spring.sql.init.mode=never", "management.health.rabbit.enabled=false",
        "INVENTORY_INTERNAL_ORDER_TOKEN=order_service_test_token_012345678901234567890"})
class InventoryUndoLostResponseIntegrationTests {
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
    @Autowired ObjectMapper mapper;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoBean InventoryCommitService.EffectAuthority authority;

    @Test
    void lostUndoResponseReplaysCommittedJournalWithoutSecondEffect() {
        // This single-test class owns a fresh PostgreSQL container; Flyway creates its schema.
        // Assert isolation instead of truncating immutable Closure history.
        for (String table : List.of("inventory", "inventory_order_guards", "reservations", "reservation_items",
                "inventory_operations", "inventory_journal_proof_history", "inventory_evidence_delivery",
                "inventory_closure_bindings", "inventory_closure_journal", "inventory_closure_tombstones",
                "inventory_closure_proof_versions", "inventory_proof_versions")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class))
                    .as("Fresh fixture table %s", table).isZero();
        }

        jdbc.update("INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)"
                + " VALUES (?, 'A', 'STORE', 'A', 10)", UUID.randomUUID());

        inventory.reserve(
                new ReserveRequest("ORD-53", "RES-53", "STORE", List.of(new Item("A", 3))),
                "reserve:ORD-53:v1");

        var commit = commitCommand("CMD-COMMIT");
        commits.commit(commit, "COMMIT-53");

        assertThat(inventory.stock("STORE", "A").availableQuantity())
                .isEqualTo(7);

        var undo = undoCommand("COMMIT-53", "expiry");
        var tx = new TransactionTemplate(transactionManager);

        // Commit the effect, but discard the response at the caller boundary.
        tx.executeWithoutResult(status ->
                commits.undo(undo, "COMMIT-53", "UNDO-53", "expiry"));

        String committedSnapshot = snapshot();

        String storedResponse = jdbc.queryForObject(
                "SELECT response_payload::text FROM inventory_operations WHERE idempotency_key = ?",
                String.class, undo.idempotencyKey());

        var freshAuthority = mock(InventoryCommitService.EffectAuthority.class);

        var freshService = new InventoryCommitService(
                new InventoryRepository(jdbc),
                new InventoryOperations(jdbc, mapper.copy()),
                Optional.of(freshAuthority),
                new InventoryClosures(jdbc));

        // Explicit transaction because the fresh instance is not a Spring proxy.
        var replay = tx.execute(status ->
                freshService.undo(undo, "COMMIT-53", "UNDO-53", "expiry"));

        assertThat(replay).isNotNull();
        assertThat(mapper.<com.fasterxml.jackson.databind.JsonNode>valueToTree(replay))
                .isEqualTo(readJson(storedResponse));

        assertThat(snapshot()).isEqualTo(committedSnapshot);

        assertThat(inventory.stock("STORE", "A").availableQuantity())
                .isEqualTo(10);
        assertThat(inventory.stock("STORE", "A").reservedQuantity())
                .isZero();
        assertThat(jdbc.queryForObject(
                "SELECT sold_quantity FROM inventory", Integer.class))
                .isZero();

        assertThat(inventory.reservation("RES-53").status())
                .isEqualTo("RELEASED");

        assertThat(jdbc.queryForList(
                "SELECT operation FROM inventory_operations", String.class))
                .containsExactlyInAnyOrder("RESERVE", "COMMIT", "UNDO_COMMIT");

        verify(authority).require("COMMIT", commit);
        verify(authority).require("UNDO_COMMIT", undo);
        verifyNoMoreInteractions(authority);
        verifyNoInteractions(freshAuthority);
    }

    private com.fasterxml.jackson.databind.JsonNode readJson(String json) {
        try {
            return mapper.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new AssertionError(e);
        }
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
