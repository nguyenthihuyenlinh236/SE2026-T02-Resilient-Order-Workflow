package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Commit;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Fence;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Reserve;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.OrderGateClient;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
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
import org.testcontainers.containers.PostgreSQLContainer;

@SpringBootTest(properties = {"inventory.evidence-delivery.fixture-enqueue-enabled=true",
        "spring.sql.init.mode=never", "management.health.rabbit.enabled=false"})
class InventoryEvidenceEnqueueIntegrationTests {
    private static final String CORRELATION = "original-trace";
    private static PostgreSQLContainer<?> postgres;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("INVENTORY_FIXTURE_JDBC");
        if (url == null) {
            postgres = new PostgreSQLContainer<>("postgres:16");
            postgres.start();
            properties.add("spring.datasource.url", postgres::getJdbcUrl);
            properties.add("spring.datasource.username", postgres::getUsername);
            properties.add("spring.datasource.password", postgres::getPassword);
        } else {
            String schema = "enqueue_" + UUID.randomUUID().toString().replace("-", "");
            properties.add("spring.flyway.default-schema", () -> schema);
            properties.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?")
                    + "currentSchema=" + schema);
            properties.add("spring.datasource.username", () -> System.getenv("INVENTORY_FIXTURE_USER"));
            properties.add("spring.datasource.password", () -> System.getenv().getOrDefault("PGPASSWORD", ""));
        }
    }

    @AfterAll
    static void stopDatabase() {
        if (postgres != null) postgres.stop();
    }

    @Autowired InventoryForwardService forward;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean OrderGateClient gate;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE inventory_evidence_delivery, inventory_journal_proof_history, inventory_operations,"
                + " reservation_items, reservations, inventory_order_guards, inventory");
        jdbc.update("""
                INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)
                VALUES (?, 'SKU', 'STORE', 'Item', 10)
                """, UUID.randomUUID());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESERVED", "REJECTED", "COMMITTED"})
    void deliveryInsertFailureRollsBackAndRetryCreatesExactlyOneDelivery(String status) {
        var reserve = reserve("REJECTED".equals(status) ? 11 : 3, CORRELATION);
        Supplier<?> effect;
        if ("COMMITTED".equals(status)) {
            forward.reserve(reserve);
            var commit = commit(reserve.fence());
            effect = () -> forward.commit(commit);
        } else {
            effect = () -> forward.reserve(reserve);
        }
        var before = snapshot();
        jdbc.execute("""
                CREATE FUNCTION reject_test_delivery() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM inventory_journal_proof_history p
                            JOIN inventory_operations o USING (operation_id) WHERE p.operation_id = NEW.operation_id) THEN
                        RAISE EXCEPTION 'Fixture expected journal and proof before enqueue';
                    END IF;
                    RAISE EXCEPTION 'Fixture rejected delivery insert' USING ERRCODE = '23514';
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER reject_test_delivery BEFORE INSERT ON inventory_evidence_delivery
                    FOR EACH ROW EXECUTE FUNCTION reject_test_delivery()
                    """);
            assertThatThrownBy(effect::get).rootCause().hasMessageContaining("Fixture rejected delivery insert");
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_test_delivery ON inventory_evidence_delivery");
            jdbc.execute("DROP FUNCTION reject_test_delivery()");
        }

        var result = effect.get();
        assertThat(jdbc.queryForMap("""
                SELECT d.state, d.next_action, d.correlation_id, d.attempt_count
                FROM inventory_evidence_delivery d JOIN inventory_operations o USING (operation_id)
                JOIN inventory_journal_proof_history p USING (operation_id) WHERE o.status = ?
                """, status)).containsEntry("state", "PENDING").containsEntry("next_action", "POST")
                .containsEntry("correlation_id", CORRELATION).containsEntry("attempt_count", 0L);
        var committed = snapshot();
        assertThat(effect.get()).isEqualTo(result);
        assertThat(snapshot()).isEqualTo(committed);
    }

    @Test
    void gateDenialAndUnsupportedFixtureCorrelationLeaveNoWrites() {
        var before = snapshot();
        assertThatThrownBy(() -> forward.reserve(reserve(3, "trace with space")))
                .isInstanceOfSatisfying(InventoryException.class, error -> assertThat(error.code()).isEqualTo("VALIDATION_ERROR"));
        verifyNoInteractions(gate);
        doThrow(new InventoryException(409, "GATE_DENIED", "Fixture rejected Gate"))
                .when(gate).requireAccepted(any(), anyString());
        assertThatThrownBy(() -> forward.reserve(reserve(3, CORRELATION)))
                .isInstanceOfSatisfying(InventoryException.class, error -> assertThat(error.code()).isEqualTo("GATE_DENIED"));
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HELD", "DELIVERED"})
    void exactAndConflictingReplaysPreserveExistingDelivery(String state) {
        var command = reserve(3, CORRELATION);
        var saved = forward.reserve(command);
        if (state.equals("HELD")) {
            jdbc.update("""
                    UPDATE inventory_evidence_delivery SET state = 'HELD', next_attempt_at = NULL,
                        attempt_count = 1, last_attempt_at = clock_timestamp(), last_failure_code = 'POST_CONFLICT'
                    """);
        } else {
            jdbc.update("""
                    UPDATE inventory_evidence_delivery SET state = 'DELIVERED', next_attempt_at = NULL, next_action = NULL,
                        attempt_count = 1, last_attempt_at = clock_timestamp(), completed_at = clock_timestamp(),
                        confirmation_source = 'POST', receipt_disposition = 'ACCEPTED', receipt_received_at = clock_timestamp()
                    """);
        }
        var before = snapshot();
        var tracing = new Fence("replay-trace", UUID.randomUUID(), 2);
        assertThat(forward.reserve(new Reserve(command.identity(), command.legacyHash(), command.request(), tracing)))
                .isEqualTo(saved);
        var id = command.identity();
        var conflicting = new CommandIdentity(id.operation(), id.orderId(), id.reservationId(), id.commandId(),
                id.intentId(), id.key(), "c".repeat(64), id.hashVersion());
        assertThatThrownBy(() -> forward.reserve(new Reserve(conflicting, command.legacyHash(), command.request(), tracing)))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(snapshot()).isEqualTo(before);
        verify(gate).requireAccepted(any(), eq(CORRELATION));
        verifyNoMoreInteractions(gate);
    }

    private Reserve reserve(int quantity, String correlation) {
        return new Reserve(identity("RESERVE", "reserve:ORD-1:v1"), "b".repeat(64),
                new ReserveRequest("ORD-1", "RES-1", "STORE", List.of(new Item("SKU", quantity))),
                new Fence(correlation, UUID.randomUUID(), 1));
    }

    private Commit commit(Fence fence) {
        return new Commit(identity("COMMIT", "inventory:commit:ORD-1:RES-1:v1"), "COMMIT-1", fence);
    }

    private CommandIdentity identity(String operation, String key) {
        return new CommandIdentity(operation, "ORD-1", "RES-1", UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), key, "a".repeat(64), "canonical-v1");
    }

    private List<String> snapshot() {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM inventory t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_order_guards t UNION ALL
                SELECT to_jsonb(t)::text FROM reservations t UNION ALL
                SELECT to_jsonb(t)::text FROM reservation_items t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_operations t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_journal_proof_history t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_evidence_delivery t ORDER BY 1
                """, String.class);
    }
}
