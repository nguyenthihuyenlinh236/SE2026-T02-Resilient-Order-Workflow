package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

class InventoryEvidenceDeliveryMigrationTests {
    private static PostgreSQLContainer<?> postgres;
    private static String url;
    private static String username;
    private static String password;

    private DriverManagerDataSource database;
    private JdbcTemplate jdbc;
    private String schema;

    @BeforeAll
    static void connect() {
        url = System.getenv("INVENTORY_FIXTURE_JDBC");
        if (url != null) {
            username = System.getenv("INVENTORY_FIXTURE_USER");
            password = System.getenv().getOrDefault("PGPASSWORD", "");
            return;
        }
        postgres = new PostgreSQLContainer<>("postgres:16");
        postgres.start();
        url = postgres.getJdbcUrl();
        username = postgres.getUsername();
        password = postgres.getPassword();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void isolateSchema() {
        schema = "delivery_" + UUID.randomUUID().toString().replace("-", "");
        database = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                username, password);
        jdbc = new JdbcTemplate(database);
    }

    @Test
    void freshInstallEnforcesProofForeignKeyAndImmutableDeliveryIdentity() {
        migrations().load().migrate();
        UUID operation = seedProof("ORD-1");
        UUID other = seedProof("ORD-2");
        insertPending(operation, "original-correlation");

        assertSqlState("23503", () -> insertPending(UUID.randomUUID(), "other"));
        assertSqlState("23505", () -> insertPending(operation, "other"));
        assertSqlState("23514", () -> insertPending(other, "correlation with space"));
        assertSqlState("55000", () -> update(operation, "operation_id = '" + other + "'"));
        assertSqlState("55000", () -> update(operation, "correlation_id = 'changed'"));
        assertSqlState("55000", () -> update(operation, "created_at = created_at + interval '1 second'"));
        assertThat(jdbc.queryForObject("SELECT correlation_id FROM inventory_evidence_delivery", String.class))
                .isEqualTo("original-correlation");
        assertThat(jdbc.queryForList("""
                SELECT indexname FROM pg_indexes WHERE schemaname = ? AND tablename = 'inventory_evidence_delivery'
                """, String.class, schema)).contains("inventory_evidence_delivery_due_idx",
                        "inventory_evidence_delivery_expiry_idx");
    }

    @Test
    void rejectsInvalidStateShapesAndDistinguishesPostReceiptFromGetConfirmation() {
        migrations().load().migrate();
        UUID operation = seedProof("ORD-1");
        insertPending(operation, "original-correlation");
        assertSqlState("23514", () -> update(operation, "next_attempt_at = NULL"));
        assertSqlState("23514", () -> update(operation, "next_action = NULL"));
        assertSqlState("23514", () -> update(operation, "attempt_count = 1"));
        assertSqlState("23514", () -> update(operation, "claim_token = gen_random_uuid()"));
        assertSqlState("23514", () -> update(operation, "lease_until = clock_timestamp()"));
        assertSqlState("23514", () -> update(operation, "receipt_disposition = 'ACCEPTED'"));

        String claimed = "state = 'IN_FLIGHT', next_attempt_at = NULL, attempt_count = 1,"
                + " last_attempt_at = clock_timestamp()";
        assertSqlState("23514", () -> update(operation, claimed + ", claim_token = gen_random_uuid()"));
        assertSqlState("23514", () -> update(operation, claimed + ", lease_until = clock_timestamp()"));
        update(operation, claimed + ", claim_token = gen_random_uuid(), lease_until = clock_timestamp()");
        String held = "state = 'HELD', claim_token = NULL, lease_until = NULL";
        assertSqlState("23514", () -> update(operation, held));
        assertSqlState("23514", () -> update(operation, held + ", last_failure_code = 'untrusted text'"));
        update(operation, held + ", last_failure_code = 'GET_INVALID_PROOF'");

        String delivered = "state = 'DELIVERED', next_action = NULL, completed_at = clock_timestamp(),"
                + " receipt_received_at = clock_timestamp()";
        assertSqlState("23514", () -> update(operation, delivered + ", confirmation_source = 'POST'"));
        assertSqlState("23514", () -> update(operation,
                delivered + ", confirmation_source = 'GET', receipt_disposition = 'DUPLICATE'"));
        update(operation, delivered + ", confirmation_source = 'GET'");
        UUID post = seedProof("ORD-2");
        insertPending(post, "post-correlation");
        update(post, delivered + ", next_attempt_at = NULL, attempt_count = 1, last_attempt_at = clock_timestamp(),"
                + " confirmation_source = 'POST', receipt_disposition = 'DUPLICATE'");
        assertThat(jdbc.queryForList("SELECT confirmation_source FROM inventory_evidence_delivery", String.class))
                .containsExactlyInAnyOrder("GET", "POST");
    }

    @Test
    void upgradeFromV009PreservesCommittedJournalAndProofWithoutBackfill() {
        migrations().target("009").load().migrate();
        UUID operation = seedProof("ORD-1");
        var journal = jdbc.queryForMap("SELECT * FROM inventory_operations WHERE operation_id = ?", operation);
        var proof = jdbc.queryForMap("SELECT * FROM inventory_journal_proof_history WHERE operation_id = ?", operation);

        assertThat(migrations().target("010").load().migrate().migrationsExecuted).isOne();

        assertThat(jdbc.queryForMap("SELECT * FROM inventory_operations WHERE operation_id = ?", operation))
                .isEqualTo(journal);
        assertThat(jdbc.queryForMap("SELECT * FROM inventory_journal_proof_history WHERE operation_id = ?", operation))
                .isEqualTo(proof);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_evidence_delivery", Integer.class)).isZero();
    }

    @Test
    void upgradeFromV010PreservesPendingDeliveryAndProofWithoutInferringClosures() {
        migrations().target("010").load().migrate();
        UUID operation = seedProof("ORD-1");
        insertPending(operation, "closure-upgrade");
        String snapshot = """
                SELECT to_jsonb(o)::text, to_jsonb(p)::text AS proof, to_jsonb(d)::text AS delivery
                FROM inventory_operations o JOIN inventory_journal_proof_history p USING (operation_id)
                JOIN inventory_evidence_delivery d USING (operation_id)
                """;
        var before = jdbc.queryForMap(snapshot);
        assertThat(migrations().target("011").load().migrate().migrationsExecuted).isOne();
        assertThat(jdbc.queryForMap(snapshot)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM inventory_closure_journal")).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM inventory_closure_tombstones")).isEmpty();
        migrations().target("014").load().migrate();
        assertThat(jdbc.queryForMap(snapshot)).isEqualTo(before);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_proof_versions v
                JOIN inventory_journal_proof_history p USING (intent_id, command_id, operation, resource_version, evidence_id)
                WHERE p.reservation_id = v.resource_id AND p.operation_id = ?
                """, Integer.class, operation)).isOne();
    }

    @Test
    void upgradeFromV014PreservesProofIndexAndDelivery() {
        migrations().target("014").load().migrate();

        UUID operation = seedProof("ORD-1");
        insertPending(operation, "release-upgrade");

        String snapshot = """
                SELECT jsonb_build_array(
                    (SELECT jsonb_agg(to_jsonb(o) ORDER BY operation_id)
                     FROM inventory_operations o),
                    (SELECT jsonb_agg(to_jsonb(p) ORDER BY operation_id)
                     FROM inventory_journal_proof_history p),
                    (SELECT jsonb_agg(to_jsonb(v) ORDER BY to_jsonb(v)::text)
                     FROM inventory_proof_versions v),
                    (SELECT jsonb_agg(to_jsonb(d) ORDER BY operation_id)
                     FROM inventory_evidence_delivery d)
                )::text
                """;

        String before = jdbc.queryForObject(snapshot, String.class);

        assertThat(migrations().target("015").load().migrate()
                .migrationsExecuted).isOne();

        assertThat(jdbc.queryForObject(snapshot, String.class))
                .isEqualTo(before);

        assertThat(jdbc.queryForObject("""
                SELECT pg_get_constraintdef(oid)
                FROM pg_constraint
                WHERE conrelid = 'inventory_journal_proof_history'::regclass
                  AND conname = 'inventory_journal_proof_history_operation_check'
                """, String.class))
                .contains("RESERVE", "COMMIT", "RELEASE");

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_proof_versions
                """, Integer.class)).isOne();

        assertSqlState("55000", () ->
                update(operation, "correlation_id = 'changed'"));
    }

    private FluentConfiguration migrations() {
        return Flyway.configure().dataSource(database).defaultSchema(schema);
    }

    private UUID seedProof(String order) {
        UUID operation = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        String reservation = "RES-" + order;
        jdbc.update("INSERT INTO inventory_order_guards(order_id) VALUES (?)", order);
        jdbc.update("""
                INSERT INTO inventory_operations(operation_id, idempotency_key, order_id, operation, payload_hash,
                    response_code, response_payload, command_id, intent_id, reservation_id, generation,
                    hash_schema_version, status, reason_code)
                VALUES (?, ?, ?, 'RESERVE', repeat('a', 64), 200,
                    '{"status":"REJECTED","reservationId":null}'::jsonb, ?, ?, ?, 1,
                    'canonical-v1', 'REJECTED', 'OUT_OF_STOCK')
                """, operation, "reserve:" + order + ":v1", order, command.toString(), intent.toString(), reservation);
        jdbc.update("""
                INSERT INTO inventory_journal_proof_history(operation_id, intent_id, command_id, operation,
                    reservation_id, resource_version, evidence_id, observed_at, evidence_hash, result)
                SELECT operation_id, ?::uuid, ?::uuid, operation, reservation_id, 1, ?, completed_at,
                    repeat('b', 64), response_payload FROM inventory_operations WHERE operation_id = ?
                """, intent, command, UUID.randomUUID().toString(), operation);
        return operation;
    }

    private void insertPending(UUID operation, String correlation) {
        jdbc.update("""
                INSERT INTO inventory_evidence_delivery(operation_id, correlation_id, state, next_action, next_attempt_at)
                VALUES (?, ?, 'PENDING', 'POST', clock_timestamp())
                """, operation, correlation);
    }

    private void update(UUID operation, String assignment) {
        jdbc.update("UPDATE inventory_evidence_delivery SET " + assignment + " WHERE operation_id = ?", operation);
    }

    private static void assertSqlState(String state, Runnable work) {
        assertThatThrownBy(work::run).rootCause().isInstanceOfSatisfying(SQLException.class,
                error -> assertThat(error.getSQLState()).isEqualTo(state));
    }
}
