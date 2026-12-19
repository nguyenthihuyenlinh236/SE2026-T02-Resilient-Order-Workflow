package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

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
