package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.inventory.repository.InventoryClosureBindings;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryClosures;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.InventoryException;
import java.util.UUID;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.service.OrderGateClient.AcceptedDecision;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    private static String currentJdbcUrl() {
        var ports = POSTGRES.getDockerClient().inspectContainerCmd(POSTGRES.getContainerId()).exec()
                .getNetworkSettings().getPorts().getBindings();
        var port = ports.get(com.github.dockerjava.api.model.ExposedPort.tcp(5432))[0].getHostPortSpec();
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + port + "/" + POSTGRES.getDatabaseName();
    }

    @Test
    void v011HistoryKeepsOriginalFenceWithoutInventingCreationTimeOrHashVersion() {
        var db = new DriverManagerDataSource(currentJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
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
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(503));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_closure_bindings", Integer.class)).isZero();
        var sameOriginal = new Binding("C3", UUID.randomUUID(), UUID.randomUUID(), intent, command, "ORD",
                "RESERVE", "RES", "reserve:ORD:v1", newKey, "a".repeat(64), "b".repeat(64), "canonical-v1");
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> bindings.bindAccepted(sameOriginal)))
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_closure_bindings", Integer.class)).isZero();
        var alternate = new Binding("C3", UUID.randomUUID(), UUID.randomUUID(), intent, newCommand, "ORD",
                "RESERVE", "RES", "reserve:ORD:v1", newKey, "a".repeat(64), "b".repeat(64), "canonical-v1");
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> bindings.bindAccepted(alternate)))
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_closure_bindings", Integer.class)).isZero();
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

    @Test
    void sharedProofVersionsSurviveContentionRollbackAndDatabaseRestart() throws Exception {
        var url = currentJdbcUrl();
        var db = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=b0",
                POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().defaultSchema("b0").dataSource(db).load().migrate();
        var jdbc = new JdbcTemplate(db);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(db));
        for (boolean closureFirst : new boolean[]{true, false}) {
            verifyProofVersions(jdbc, transactions, closureFirst);
        }
        var stored = "SELECT snapshot::text FROM inventory_closure_proof_versions ORDER BY closure_id";
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE inventory_proof_versions"))
                .hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE inventory_closure_proof_versions"))
                .hasStackTraceContaining("append-only");
        var beforeRestart = jdbc.queryForList(stored, String.class);
        POSTGRES.getDockerClient().restartContainerCmd(POSTGRES.getContainerId()).exec();
        db.setUrl(currentJdbcUrl() + "?currentSchema=b0");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(40)).ignoreExceptions()
                .untilAsserted(() -> assertThat(jdbc.queryForList(stored, String.class)).isEqualTo(beforeRestart));
        for (var row : jdbc.queryForList("""
                SELECT b.original_intent_id, b.original_command_id, p.resource_version, p.snapshot
                FROM inventory_closure_proof_versions p JOIN inventory_closure_bindings b USING (closure_id)
                """)) {
            var exact = new InventoryJournalProofs(jdbc, false).findExact((UUID) row.get("original_intent_id"),
                    ((java.math.BigDecimal) row.get("resource_version")).toBigIntegerExact(),
                    "RESERVE", (UUID) row.get("original_command_id")).orElseThrow();
            assertThat(exact).isEqualTo(new ObjectMapper().readTree(row.get("snapshot").toString()));
        }
    }

    private static void verifyProofVersions(JdbcTemplate jdbc, TransactionTemplate tx, boolean closureFirst) {
        var intent = UUID.randomUUID();
        var command = UUID.randomUUID();
        var order = closureFirst ? "CLOSURE-FIRST" : "NORMAL-FIRST";
        var resource = "RES-" + order;
        var binding = new Binding("C-" + order, UUID.randomUUID(), UUID.randomUUID(), intent, command, order,
                "RESERVE", resource, "reserve:" + order + ":v1",
                "closure:inventory-service:RESERVE:" + command + ":" + resource + ":v1",
                "a".repeat(64), "b".repeat(64), "canonical-v1");
        var original = new CommandIdentity("RESERVE", order, resource, command.toString(), intent.toString(),
                binding.originalKey(), binding.originalHash(), binding.hashVersion());
        var proofs = new InventoryJournalProofs(jdbc, false);
        jdbc.update("INSERT INTO inventory_order_guards(order_id) VALUES (?)", order);
        Runnable insertNormalJournal = () -> {
            jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id = ? FOR UPDATE",
                    String.class, order);
            jdbc.update("""
                    INSERT INTO inventory_operations(operation_id, idempotency_key, order_id, operation, payload_hash,
                        response_code, response_payload, command_id, intent_id, reservation_id, generation,
                        hash_schema_version, status, reason_code)
                    VALUES (?, ?, ?, 'RESERVE', repeat('a',64), 200, '{"status":"REJECTED"}'::jsonb,
                            ?, ?, ?, 1, 'canonical-v1', 'REJECTED', 'OUT_OF_STOCK')
                    """, UUID.randomUUID(), binding.originalKey(), order, command.toString(), intent.toString(), resource);
        };
        Runnable normal = () -> {
            insertNormalJournal.run();
            proofs.saveNormal(original, new ObjectMapper().createObjectNode().put("status","REJECTED"), order);
        };
        Runnable closure = () -> {
            new InventoryClosureBindings(jdbc).bindAccepted(binding);
            jdbc.update("""
                    INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                        command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,hash_schema_version)
                    VALUES (?,?,?,'RESERVE',?,?,?,repeat('a',64),repeat('b',64),1,'EFFECT_UNRESOLVED','canonical-v1')
                    """, binding.closureId(), binding.closureKey(), order, resource, command, intent);
            proofs.saveClosureProof(binding, new AcceptedDecision(UUID.randomUUID(), "ITX-" + order,
                    UUID.randomUUID(), java.time.Instant.now(), 1));
        };
        var first = closureFirst ? closure : normal;
        var second = closureFirst ? normal : closure;
        tx.executeWithoutResult(t -> { first.run(); t.setRollbackOnly(); });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_proof_versions WHERE intent_id=?",
                Integer.class, intent)).isZero();
        tx.executeWithoutResult(t -> first.run());
        var one = java.math.BigInteger.ONE;
        var firstProof = proofs.findExact(intent, one, "RESERVE", command).orElseThrow();
        if (closureFirst) {
            // Simulate a V009 binary that still sees an empty normal-proof stream and picks v1.
            assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
                insertNormalJournal.run();
                jdbc.update("""
                        INSERT INTO inventory_journal_proof_history(operation_id, intent_id, command_id, operation,
                            reservation_id, resource_version, evidence_id, observed_at, evidence_hash, result)
                        SELECT operation_id, ?::uuid, ?::uuid, operation, reservation_id, 1, 'legacy-writer',
                               completed_at, repeat('a',64), '{}'::jsonb
                        FROM inventory_operations WHERE intent_id = ?
                        """, intent, command, intent.toString());
            })).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations WHERE intent_id=?",
                    Integer.class, intent.toString())).isZero();
        }
        // Run the second writer on another backend while the original guard is held.
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var backend = new java.util.concurrent.CompletableFuture<Integer>();
        try {
            var queued = tx.execute(t -> {
                jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id=? FOR UPDATE",
                        String.class, order);
                var task = executor.submit(() -> tx.executeWithoutResult(other -> {
                    jdbc.execute("SET LOCAL lock_timeout = '10s'");
                    backend.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    second.run();
                }));
                int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                int pid = backend.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() ->
                        jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holder, pid));
                return task;
            });
            queued.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new AssertionError("Competing owner writer did not complete", ex);
        } finally {
            executor.shutdownNow();
        }
        var reader = new InventoryJournalProofs(jdbc, false);
        assertThat(reader.findExact(intent, one, "RESERVE", command)).contains(firstProof);
        var later = reader.findExact(intent, java.math.BigInteger.TWO, "RESERVE", command).orElseThrow();
        assertThat(later.get("resourceVersion").intValue()).isEqualTo(2);
        assertThat(later.get("closure").isNull()).isEqualTo(closureFirst);
        assertThat(later.get("evidenceHash")).isNotEqualTo(firstProof.get("evidenceHash"));
        assertThat(reader.findExact(intent, one, "RESERVE", UUID.randomUUID())).isEmpty();
    }
}
