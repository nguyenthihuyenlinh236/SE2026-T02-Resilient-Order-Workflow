package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class InventoryCancelMigrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource db;
    private JdbcTemplate jdbc;

    @BeforeEach
    void isolateSchema() {
        String schema = "cancel_" + UUID.randomUUID().toString().replace("-", "");
        db = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(db);
        jdbc.execute("CREATE SCHEMA " + schema);
        String url = POSTGRES.getJdbcUrl();
        db.setUrl(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);
    }

    private Flyway migrate(String target) {
        var flyway = Flyway.configure().dataSource(db).target(target).load();
        flyway.migrate();
        flyway.validate();
        return flyway;
    }

    private void guard(String order) {
        jdbc.update("INSERT INTO inventory_order_guards(order_id,cancellation_recorded,cancelled_at) VALUES (?,true,now())", order);
    }

    private void journal(String order, String reservation, String status, boolean omitId) {
        guard(order);
        jdbc.update("""
                INSERT INTO inventory_operations(order_id,operation,idempotency_key,command_id,intent_id,
                    payload_hash,response_code,response_payload,reservation_id,generation,hash_schema_version,status)
                SELECT order_id,'CANCEL',k,gen_random_uuid(),gen_random_uuid(),repeat('a',64),200,
                    jsonb_build_object('orderId',order_id,'idempotencyKey',k,'status','CANCELLATION_RECORDED',
                        'cancelledAt',cancelled_at,'reservationStatus',?::text)
                    || CASE WHEN ? THEN '{}'::jsonb ELSE jsonb_build_object('reservationId',?::text) END,
                    ?,1,'canonical-v1','CANCELLATION_RECORDED'
                FROM (SELECT *, 'inventory:cancel:'||order_id||':v1' k FROM inventory_order_guards WHERE order_id=?) g
                """, status, omitId, reservation, reservation, order);
    }

    private static final String PROOF = """
            INSERT INTO inventory_journal_proof_history(operation_id,intent_id,command_id,operation,
                reservation_id,cancel_order_id,resource_version,evidence_id,observed_at,evidence_hash,result)
            SELECT operation_id,intent_id::uuid,command_id::uuid,'CANCEL',reservation_id,order_id,
                1,'proof-'||order_id,completed_at,repeat('b',64),
                jsonb_build_object('reservationStatus',response_payload->>'reservationStatus')
            FROM inventory_operations WHERE order_id=?
            """;

    private void reject(String state, Runnable action) {
        var failure = catchThrowable(action::run);
        assertThat(failure).hasRootCauseInstanceOf(SQLException.class);
        while (failure.getCause() != null) failure = failure.getCause();
        assertThat(((SQLException) failure).getSQLState()).isEqualTo(state);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    @Test
    void freshNullOrdersAreDistinctAndBindingFailuresLeaveNoDeliveryOrVersion() {
        migrate("016");
        for (String order : List.of("A", "B")) journal(order, null, "NOT_CREATED", false);
        journal("C", "R", "RELEASED", false);
        journal("D", "R2", "REJECTED", false);
        journal("Missing", null, "NOT_CREATED", true);
        journal("Bad", null, "RELEASED", false);
        journal("BadId", "R3", "NOT_CREATED", false);
        for (String order : List.of("Missing", "Bad", "BadId"))
            reject("23514", () -> jdbc.update(PROOF, order));

        for (String pair : List.of("AB", "BA")) {
            String from = pair.substring(0, 1);
            String to = pair.substring(1);
            reject("23514", () -> jdbc.update(PROOF.replace("reservation_id,order_id,", "reservation_id,'" + to + "',"), from));
        }
        for (String field : List.of("intent_id::uuid", "command_id::uuid"))
            reject("23514", () -> jdbc.update(PROOF.replace(field, "gen_random_uuid()"), "A"));
        reject("23514", () -> jdbc.update(PROOF.replace("reservation_id,order_id,", "'Other',order_id,"), "C"));
        reject("23514", () -> jdbc.update(PROOF.replace("completed_at,", "completed_at+interval '1 second',"), "A"));
        reject("23503", () -> jdbc.update(PROOF.replace("reservation_id,order_id,", "reservation_id,'Absent',"), "A"));
        reject("23503", () -> jdbc.update(PROOF.replace("SELECT operation_id,", "SELECT gen_random_uuid(),"), "A"));
        reject("23503", () -> jdbc.execute("""
                INSERT INTO inventory_evidence_delivery(operation_id,correlation_id,state,next_action,next_attempt_at)
                VALUES(gen_random_uuid(),'test','PENDING','POST',now())
                """));
        for (String operation : List.of("RESERVE", "COMMIT", "RELEASE")) {
            String normal = PROOF.replace("'CANCEL',reservation_id,order_id,", "'" + operation + "',NULL,NULL,");
            reject("23514", () -> jdbc.update(normal, "A"));
        }
        reject("23514", () -> jdbc.update(PROOF.replace("reservation_id,order_id,", "NULL,order_id,")
                .replace("response_payload->>'reservationStatus'", "'NOT_CREATED'"), "C"));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        reject("23514", () -> tx.executeWithoutResult(status -> {
            jdbc.update(PROOF, "A");
            jdbc.execute("""
                    INSERT INTO inventory_evidence_delivery(operation_id,correlation_id,state,next_action,next_attempt_at)
                    SELECT operation_id,'test','PENDING','POST',now() FROM inventory_journal_proof_history
                    """);
            jdbc.update(PROOF.replace("reservation_id,order_id,", "reservation_id,'D',"), "B");
        }));
        for (String table : List.of("inventory_evidence_delivery", "inventory_proof_versions",
                "inventory_journal_proof_history", "reservations")) assertThat(count(table)).isZero();

        assertThat(jdbc.update(PROOF, "A")).isOne();
        reject("23505", () -> jdbc.update(PROOF.replace("'proof-'||order_id", "'proof-A'"), "B"));
        for (String order : List.of("B", "C", "D")) assertThat(jdbc.update(PROOF, order)).isOne();
        assertThat(jdbc.queryForList("""
                SELECT resource_id FROM inventory_proof_versions WHERE operation='CANCEL' AND resource_version=1
                """, String.class)).containsExactlyInAnyOrder("A", "B", "C", "D");
        for (String table : List.of("inventory_operations", "inventory_journal_proof_history", "inventory_proof_versions")) {
            reject("55000", () -> jdbc.execute("UPDATE " + table + " SET operation=operation"));
            reject("55000", () -> jdbc.execute("DELETE FROM " + table));
        }
    }

    @Test
    void wrongJournalOperationAndDifferentIntentCannotBypassResourceBinding() {
        migrate("016");
        journal("Bound", null, "NOT_CREATED", false);
        // Reuse the CANCEL snapshot and IDs on an unrelated journal operation.
        jdbc.execute("""
                INSERT INTO inventory_operations(order_id,operation,idempotency_key,command_id,intent_id,
                    payload_hash,response_code,response_payload,completed_at,generation,hash_schema_version,status)
                SELECT order_id,'RELEASE','unrelated',command_id,intent_id,payload_hash,response_code,
                    response_payload,completed_at,generation,hash_schema_version,status
                FROM inventory_operations WHERE order_id='Bound'
                """);
        reject("23514", () -> jdbc.update(PROOF + " AND operation='RELEASE'", "Bound"));
        assertThat(count("inventory_proof_versions")).isZero();
        jdbc.update(PROOF + " AND operation='CANCEL'", "Bound");
        // Different intent avoids the registry PK. The order/version unique key must still reject.
        jdbc.execute("""
                INSERT INTO inventory_closure_bindings
                SELECT 'cl-Bound',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),cmd,
                    'Bound','CANCEL','Bound','inventory:cancel:Bound:v1',
                    'closure:inventory-service:CANCEL:'||cmd||':Bound:v1',
                    repeat('a',64),repeat('c',64),'canonical-v1' FROM (SELECT gen_random_uuid() cmd) c
                """);
        reject("23505", () -> closureProof("Bound", 1));
        assertThat(count("inventory_closure_proof_versions")).isZero();
        assertThat(count("inventory_proof_versions")).isOne();
    }

    private void closure(String order) {
        jdbc.update("""
                INSERT INTO inventory_closure_bindings
                SELECT 'cl-'||order_id,gen_random_uuid(),gen_random_uuid(),intent_id::uuid,command_id::uuid,
                    order_id,'CANCEL',order_id,idempotency_key,
                    'closure:inventory-service:CANCEL:'||command_id||':'||order_id||':v1',
                    payload_hash,repeat('c',64),'canonical-v1'
                FROM inventory_operations WHERE order_id=?
                """, order);
    }

    private void closureProof(String order, int version) {
        jdbc.update("""
                INSERT INTO inventory_closure_proof_versions
                VALUES(?,?,?,gen_random_uuid(),'tx',gen_random_uuid(),now(),1,'{"status":"NO_EFFECT"}')
                """, "cl-" + order, version, "closure-" + order + version);
    }

    private void historicalRows() {
        guard("Legacy");
        jdbc.execute("""
                INSERT INTO inventory_operations(order_id,operation,idempotency_key,payload_hash,
                    response_code,response_payload,hash_schema_version)
                VALUES('Legacy','CANCEL','inventory:cancel:Legacy:v1',repeat('f',64),200,'{}','legacy-cancel-v1')
                """);
        for (String state : List.of("PENDING", "IN_FLIGHT", "HELD", "DELIVERED")) guard(state);
        jdbc.execute("""
                INSERT INTO inventory_operations(order_id,operation,idempotency_key,command_id,intent_id,
                    payload_hash,response_code,response_payload,reservation_id,generation,hash_schema_version,status,commit_id)
                SELECT order_id,op,'old-'||order_id,gen_random_uuid(),gen_random_uuid(),repeat('a',64),
                    200,jsonb_build_object('orderId',order_id),'R-'||order_id,1,'canonical-v1',outcome,
                    CASE WHEN op='COMMIT' THEN 'commit1' END
                FROM (VALUES ('PENDING','RESERVE','RESERVED'),('HELD','COMMIT','COMMITTED'),
                    ('DELIVERED','RELEASE','RELEASED'),('IN_FLIGHT','RESERVE','RESERVED')) v(order_id,op,outcome)
                """);
        jdbc.execute("""
                INSERT INTO inventory_journal_proof_history
                SELECT operation_id,intent_id::uuid,command_id::uuid,operation,reservation_id,1,'ev-'||order_id,
                    completed_at,repeat('b',64),jsonb_build_object('reservationStatus',status)
                FROM inventory_operations WHERE operation<>'CANCEL'
                """);
        jdbc.execute("""
                INSERT INTO inventory_evidence_delivery(operation_id,correlation_id,state,next_action,next_attempt_at,
                    attempt_count,last_attempt_at,claim_token,lease_until,completed_at,confirmation_source,
                    receipt_received_at,last_failure_code)
                SELECT operation_id,'corr',order_id,CASE WHEN order_id<>'DELIVERED' THEN 'GET' END,
                    CASE WHEN order_id='PENDING' THEN now() END,1,now(),
                    CASE WHEN order_id='IN_FLIGHT' THEN gen_random_uuid() END,
                    CASE WHEN order_id='IN_FLIGHT' THEN now()+interval '1 minute' END,
                    CASE WHEN order_id='DELIVERED' THEN now() END,
                    CASE WHEN order_id='DELIVERED' THEN 'GET' END,
                    CASE WHEN order_id='DELIVERED' THEN now() END,
                    CASE WHEN order_id='HELD' THEN 'POST_CONFLICT' END
                FROM inventory_operations WHERE operation<>'CANCEL'
                """);
        guard("History");
        jdbc.execute("""
                INSERT INTO inventory_closure_bindings
                SELECT 'cl-History',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),cmd,
                    'History','CANCEL','History','inventory:cancel:History:v1',
                    'closure:inventory-service:CANCEL:'||cmd||':History:v1',
                    repeat('a',64),repeat('c',64),'canonical-v1' FROM (SELECT gen_random_uuid() cmd) c
                """);
        closureProof("History", 1);
    }

    private List<String> snapshot() {
        return List.of("inventory_operations", "inventory_order_guards", "inventory_journal_proof_history",
                "inventory_evidence_delivery", "inventory_closure_bindings", "inventory_closure_proof_versions",
                "inventory_proof_versions", "flyway_schema_history").stream().map(table -> {
            String row = table.equals("inventory_journal_proof_history") ? "(to_jsonb(t)-'cancel_order_id')" : "to_jsonb(t)";
            String filter = table.equals("flyway_schema_history") ? " WHERE version <> '016'" : "";
            return jdbc.queryForObject("SELECT jsonb_agg(" + row + " ORDER BY " + row + ")::text FROM "
                    + table + " t" + filter, String.class);
        }).toList();
    }

    @Test
    void upgradePreservesHistoryAndSharesClosureStream() {
        migrate("015");
        historicalRows();
        var before = snapshot();
        migrate("016");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(count("inventory_journal_proof_history WHERE cancel_order_id IS NOT NULL")).isZero();
        assertThat(count("inventory_proof_versions")).isEqualTo(5);
        journal("R-PENDING", null, "NOT_CREATED", false);
        closure("R-PENDING");
        jdbc.update(PROOF, "R-PENDING");
        reject("23505", () -> closureProof("R-PENDING", 1));
        closureProof("R-PENDING", 2);
        journal("Reverse", null, "NOT_CREATED", false);
        closure("Reverse");
        closureProof("Reverse", 1);
        reject("23505", () -> jdbc.update(PROOF, "Reverse"));
        jdbc.update(PROOF.replace("1,'proof-'", "2,'proof-'"), "Reverse");
        assertThat(count("inventory_proof_versions")).isEqualTo(9);
    }

    @Test
    void orphanRegistryAbortsUpgradeWithoutRepair() {
        migrate("015");
        historicalRows();
        jdbc.execute("""
                INSERT INTO inventory_proof_versions VALUES
                (gen_random_uuid(),gen_random_uuid(),'CANCEL','Orphan',1,'orphan')
                """);
        var before = snapshot();
        var failure = catchThrowable(() -> migrate("016"));
        assertThat(failure).isInstanceOf(FlywayException.class).hasStackTraceContaining("registry differs from history");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(count("information_schema.columns WHERE table_schema=current_schema()"
                + " AND table_name='inventory_journal_proof_history' AND column_name='cancel_order_id'")).isZero();
    }
}
