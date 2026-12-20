package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.inventory.repository.InventoryClosureBindings;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryClosures;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.InventoryException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class InventoryClosureMigrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @Test
    void v011HistoryKeepsOriginalFenceWithoutInventingCreationTimeOrHashVersion() {
        var db = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(db);
        Flyway.configure().dataSource(db).target("011").load().migrate();
        var command = UUID.randomUUID();
        var intent = UUID.randomUUID();
        String key = "closure:inventory-service:RESERVE:" + command + ":RES:v1";
        new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(tx -> {
            jdbc.update("INSERT INTO inventory_order_guards(order_id) VALUES ('ORD')");
            jdbc.update("""
                    INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                        command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,closed_at)
                    VALUES ('C1',?,'ORD','RESERVE','RES',?,?,repeat('a',64),repeat('b',64),2,'NO_EFFECT',now())
                    """, key, command, intent);
            jdbc.update("""
                    INSERT INTO inventory_closure_tombstones
                        (closure_id,order_id,operation,command_id,resource_id,closed_generation)
                    VALUES ('C1','ORD','RESERVE',?,'RES',2)
                    """, command);
        });
        String history = """
                SELECT jsonb_strip_nulls(to_jsonb(j))::text AS journal,
                       jsonb_strip_nulls(to_jsonb(t))::text AS tombstone
                FROM inventory_closure_journal j JOIN inventory_closure_tombstones t USING (closure_id)
                """;
        var before = jdbc.queryForMap(history);
        var flyway = Flyway.configure().dataSource(db).target("012").load();
        assertThat(flyway.migrate().migrationsExecuted).isOne();
        flyway.validate();
        assertThat(jdbc.queryForMap(history)).isEqualTo(before);
        var bindingMigration = Flyway.configure().dataSource(db).target("013").load();
        assertThat(bindingMigration.migrate().migrationsExecuted).isOne();
        bindingMigration.validate();
        assertThat(jdbc.queryForMap(history)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_closure_bindings", Integer.class)).isZero();

        var insert = """
                INSERT INTO inventory_closure_bindings
                    (closure_id, closure_intent_id, closure_command_id, original_intent_id, original_command_id,
                     order_id, operation, resource_id, original_key, closure_key, original_payload_hash,
                     closure_request_hash, hash_schema_version)
                VALUES (?, ?, ?, ?, ?, 'ORD', 'RESERVE', 'RES', 'reserve:ORD:v1', ?, repeat('a',64),
                        repeat('b',64), 'canonical-v1')
                """;
        var closureIntent = UUID.randomUUID();
        var closureCommand = UUID.randomUUID();
        var newOriginal = UUID.randomUUID();
        var newCommand = UUID.randomUUID();
        var newKey = "closure:inventory-service:RESERVE:" + newCommand + ":RES:v1";

        var bindings = new InventoryClosureBindings(jdbc);
        var originalBinding = new Binding("C2", closureIntent, closureCommand, newOriginal, newCommand, "ORD",
                "RESERVE", "RES", "reserve:ORD:v1", newKey, "a".repeat(64), "b".repeat(64), "canonical-v1");
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(db));
        var legacyBinding = new Binding("C1", closureIntent, closureCommand, intent, command, "ORD",
                "RESERVE", "RES", "reserve:ORD:v1", key, "a".repeat(64), "b".repeat(64), "canonical-v1");
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> bindings.bindAccepted(legacyBinding)))
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        transactions.executeWithoutResult(tx -> {
            assertThat(bindings.matchesExisting(originalBinding)).isFalse();
            bindings.bindAccepted(originalBinding);
            tx.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_closure_bindings", Integer.class)).isZero();
        transactions.executeWithoutResult(tx -> {
            bindings.bindAccepted(originalBinding);
            assertThat(bindings.matchesExisting(originalBinding)).isTrue();
            bindings.bindAccepted(originalBinding);
        });
        var wrongC = new Binding("C2", UUID.randomUUID(), closureCommand, newOriginal, newCommand, "ORD",
                "RESERVE", "RES", "reserve:ORD:v1", newKey, "a".repeat(64), "b".repeat(64), "canonical-v1");
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> bindings.bindAccepted(wrongC)))
                .isInstanceOf(InventoryException.class).hasMessageContaining("Closure binding mismatch");
        var anotherCommand = UUID.randomUUID();
        assertThatThrownBy(() -> jdbc.update(insert, "C3", UUID.randomUUID(), UUID.randomUUID(),
                newOriginal, anotherCommand, "closure:inventory-service:RESERVE:" + anotherCommand + ":RES:v1"))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        for (String mutation : java.util.List.of("UPDATE inventory_closure_bindings SET closure_request_hash=repeat('c',64)",
                "DELETE FROM inventory_closure_bindings", "TRUNCATE inventory_closure_bindings")) {
            assertThatThrownBy(() -> jdbc.execute(mutation))
                    .hasRootCauseInstanceOf(java.sql.SQLException.class)
                    .hasStackTraceContaining("append-only");
        }
        assertThat(jdbc.queryForObject("SELECT closure_command_id FROM inventory_closure_bindings", UUID.class))
                .isEqualTo(closureCommand);
        var repo = new InventoryClosures(jdbc);
        var original = new CommandIdentity("RESERVE", "ORD", "RES", command.toString(), intent.toString(),
                "reserve:ORD:v1", "a".repeat(64), "canonical-v1");
        assertThatThrownBy(() -> repo.find("C1", original, "b".repeat(64))).isInstanceOf(InventoryException.class);
        assertThatThrownBy(() -> new TransactionTemplate(new DataSourceTransactionManager(db))
                .executeWithoutResult(tx -> {
                    jdbc.queryForObject("SELECT order_id FROM inventory_order_guards FOR UPDATE", String.class);
                    repo.requireOpen(original, 2);
                })).isInstanceOf(InventoryException.class);
    }
}
