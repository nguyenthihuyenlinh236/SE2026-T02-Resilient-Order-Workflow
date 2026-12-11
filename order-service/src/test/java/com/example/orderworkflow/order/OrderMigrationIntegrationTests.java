package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class OrderMigrationIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void upgradesLegacyOrdersWithoutInventingAuthorityEvidenceOrLosingData() throws Exception {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target(MigrationVersion.fromVersion("1")).load().migrate();
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,"
                    + "reservation_id,correlation_id,created_at,updated_at,expire_at) VALUES "
                    + "('ORD-legacy','CUSTOMER-1','CLIENT-1','STORE-1',100.00,'VND','RES-legacy','corr',"
                    + "clock_timestamp()-interval '1 minute',clock_timestamp(),clock_timestamp()+interval '14 minutes')");
            statement.executeUpdate("INSERT INTO order_items(order_id,sku,quantity,unit_price) "
                    + "VALUES ('ORD-legacy','SKU-1',2,50.00)");
        }

        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target(MigrationVersion.fromVersion("5")).load().migrate();

        var legacyClaim = UUID.randomUUID();
        String legacyHash;
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                        reservation_id,correlation_id,created_at,updated_at,expire_at)
                    SELECT 'ORD-' || fixture,customer_id,client_id,store_id,total_amount,currency,
                        'RES-' || fixture,correlation_id,created_at,updated_at,expire_at
                    FROM orders CROSS JOIN (VALUES ('unknown'),('terminal')) AS f(fixture)
                    WHERE order_id='ORD-legacy'
                    """);
            statement.executeUpdate("""
                    UPDATE orders SET capture_status='UNKNOWN',payment_id='PAY-unknown'
                    WHERE order_id='ORD-unknown'
                    """);
            statement.executeUpdate("""
                    INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,completed_at)
                    VALUES (gen_random_uuid(),'ORD-unknown','RECONCILING','FORWARD','CAPTURE',NULL),
                           (gen_random_uuid(),'ORD-terminal','COMPLETED','FORWARD',NULL,clock_timestamp())
                    """);
            statement.executeUpdate("""
                    INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,
                        idempotency_key,request_payload,saga_payload,payload_hash,status,attempt_count)
                    SELECT gen_random_uuid(),saga_id,'CAPTURE',gen_random_uuid(),'corr',
                        'capture-legacy','{}','{}',repeat('a',64),'UNKNOWN',1
                    FROM sagas WHERE order_id='ORD-unknown'
                    """);
            statement.executeUpdate("""
                    UPDATE orders SET status='EXPIRED',expired_at=updated_at,terminal_at=updated_at,
                        capture_status='SUCCEEDED',capture_verified=TRUE,payment_id='PAY-terminal',
                        captured_amount=total_amount,captured_currency=currency
                    WHERE order_id='ORD-terminal'
                    """);
            statement.executeUpdate("""
                    INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,
                        idempotency_key,request_payload,saga_payload,payload_hash,status,attempt_count,
                        result_payload,completed_at)
                    SELECT gen_random_uuid(),saga_id,'CAPTURE',gen_random_uuid(),'corr',
                        'capture-terminal','{}','{}',repeat('c',64),'SUCCEEDED',1,
                        '{"paymentId":"PAY-terminal","status":"SUCCEEDED"}',clock_timestamp()
                    FROM sagas WHERE order_id='ORD-terminal'
                    """);
            statement.executeUpdate("""
                    INSERT INTO outbox_events(event_id,event_type,aggregate_id,correlation_id,payload,payload_hash)
                    VALUES ('00000000-0000-4000-8000-000000000001','OrderExpired','ORD-terminal',
                        'corr','{"legacy":true}',repeat('b',64))
                    """);
            statement.executeUpdate("UPDATE orders SET claim_token='" + legacyClaim + "',"
                    + "claimed_at=clock_timestamp(),lease_until=clock_timestamp()+interval '30 seconds' "
                    + "WHERE order_id='ORD-legacy'");
            statement.executeUpdate("UPDATE sagas SET branch='EXPIRATION' WHERE order_id='ORD-legacy'");
            try (var row = statement.executeQuery("SELECT payload_hash FROM saga_steps st JOIN sagas s "
                    + "ON s.saga_id=st.saga_id WHERE s.order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                legacyHash = row.getString(1);
            }
        }

        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .load().migrate();

        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            try (var row = statement.executeQuery("SELECT status,reservation_status,reservation_verified,capture_status,"
                    + "capture_verified,refund_status,refund_verified,owner_principal_id,consent_status "
                    + "FROM orders WHERE order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("status")).isEqualTo("PENDING");
                assertThat(row.getString("reservation_status")).isEqualTo("NOT_CREATED");
                assertThat(row.getBoolean("reservation_verified")).isFalse();
                assertThat(row.getString("capture_status")).isEqualTo("NOT_STARTED");
                assertThat(row.getBoolean("capture_verified")).isFalse();
                assertThat(row.getString("refund_status")).isEqualTo("NOT_REQUIRED");
                assertThat(row.getBoolean("refund_verified")).isFalse();
                assertThat(row.getString("owner_principal_id")).isNull();
                assertThat(row.getString("consent_status")).isEqualTo("LEGACY_UNVERIFIED");
            }
            try (var row = statement.executeQuery("SELECT s.status,s.branch,s.claim_token,s.generation,"
                    + "st.status,st.request_payload,st.saga_payload,i.payload_hash,i.hash_schema_version "
                    + "FROM sagas s JOIN saga_steps st ON st.saga_id=s.saga_id "
                    + "JOIN saga_intents i ON i.intent_id=st.intent_id WHERE s.order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("RUNNING");
                assertThat(row.getString(2)).isEqualTo("EXPIRY");
                assertThat(row.getObject(3, UUID.class)).isNull();
                assertThat(row.getLong(4)).isOne();
                assertThat(row.getString(5)).isEqualTo("NOT_STARTED");
                assertThat(row.getString(6)).doesNotContain("schemaVersion").contains("SKU-1");
                assertThat(row.getString(7)).contains("schemaVersion");
                assertThat(row.getString(8)).isEqualTo(legacyHash);
                assertThat(row.getString(9)).isEqualTo("legacy-pre-v006");
            }
            try (var row = statement.executeQuery("SELECT count(*) FROM order_items WHERE order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isOne();
            }
            try (var row = statement.executeQuery("SELECT status,username,password_hash FROM users "
                    + "WHERE principal_id='CUSTOMER-1'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("status")).isEqualTo("LEGACY_PENDING");
                assertThat(row.getString("username")).isNull();
                assertThat(row.getString("password_hash")).isNull();
            }
            try (var row = statement.executeQuery("SELECT count(*) FROM payment_obligations "
                    + "WHERE order_id='ORD-legacy' AND current_attempt_id IS NULL")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isOne();
            }
            try (var row = statement.executeQuery("SELECT count(*) FROM verified_evidence "
                    + "WHERE order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isZero();
            }
            assertThat(count(statement, """
                    SELECT count(*) FROM orders WHERE order_id='ORD-legacy' AND claim_token IS NOT NULL
                    """)).isOne();
            assertThat(count(statement, """
                    SELECT count(*) FROM sagas WHERE forward_dispatch_open OR claim_token IS NOT NULL
                    """)).isZero();
            assertThat(count(statement, """
                    SELECT count(*) FROM payment_obligations p
                    JOIN payment_attempts a ON a.attempt_id=p.current_attempt_id
                    JOIN saga_intents i ON i.intent_id=a.intent_id
                    WHERE p.order_id='ORD-unknown' AND p.owner_principal_id IS NULL
                      AND p.successful_attempt_id IS NULL AND a.status='UNKNOWN'
                      AND a.payment_id='PAY-unknown' AND a.idempotency_key='capture-legacy'
                      AND a.payload_hash=repeat('a',64) AND i.payment_attempt_id=a.attempt_id
                      AND i.status='LEGACY_UNVERIFIED' AND i.dispatch_authorized_at IS NULL
                    """)).isOne();
            assertThat(count(statement, """
                    SELECT count(*) FROM orders o JOIN sagas s USING(order_id)
                    JOIN outbox_events e USING(order_id)
                    WHERE o.order_id='ORD-terminal' AND o.status='EXPIRED' AND o.terminal_at IS NOT NULL
                      AND s.branch='EXPIRY' AND s.status='COMPLETED' AND NOT s.forward_dispatch_open
                      AND e.event_id='00000000-0000-4000-8000-000000000001'
                      AND e.payload='{"legacy":true}'::jsonb AND e.payload_hash=repeat('b',64)
                      AND e.aggregate_version IS NULL AND e.envelope IS NULL
                      AND e.routing_key IS NULL AND e.publish_status='NEW'
                    """)).isOne();
            assertThat(count(statement, """
                    SELECT count(*) FROM orders o JOIN sagas s USING(order_id)
                    JOIN payment_obligations p ON p.order_id=o.order_id
                    JOIN payment_attempts a ON a.attempt_id=p.current_attempt_id
                    JOIN saga_steps st ON st.saga_id=s.saga_id AND st.intent_id=a.intent_id
                    JOIN saga_intents i ON i.intent_id=st.intent_id
                    WHERE o.order_id='ORD-terminal' AND o.capture_status='SUCCEEDED'
                      AND st.result_payload->>'status'='SUCCEEDED' AND a.payment_id='PAY-terminal'
                      AND a.status='UNKNOWN' AND a.debit_evidence IS NULL AND p.successful_attempt_id IS NULL
                      AND i.status='LEGACY_UNVERIFIED' AND i.closed_at IS NULL AND st.completed_at IS NOT NULL
                    """)).isOne();
            assertThat(count(statement, "SELECT count(*) FROM gate_invocations")).isZero();
            assertThat(count(statement, "SELECT count(*) FROM verified_evidence")).isZero();
            assertThat(count(statement, "SELECT count(*) FROM order_idempotency")).isZero();
            statement.executeUpdate("""
                    UPDATE users SET status='ACTIVE',username='customer-1',password_hash='test-fixture'
                    WHERE principal_id='CUSTOMER-1'
                    """);
            assertThat(count(statement, """
                    SELECT count(*) FROM orders WHERE owner_principal_id='CUSTOMER-1'
                    """)).isZero();
            assertThat(count(statement, """
                    SELECT count(*) FROM payment_obligations WHERE owner_principal_id='CUSTOMER-1'
                    """)).isZero();
            assertThatThrownBy(() -> statement.executeUpdate("""
                    INSERT INTO order_idempotency(owner_principal_id,idempotency_key,payload_hash,
                        hash_schema_version,order_id,response_code,response_payload,completed_at)
                    VALUES ('CUSTOMER-1','owned-replay',repeat('a',64),'test','ORD-legacy',202,'{}',clock_timestamp())
                    """)).isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23503"));
            assertThat(count(statement, """
                    SELECT count(*) FROM order_items WHERE order_id='ORD-legacy'
                      AND unit_price=50.00 AND currency='VND'
                    """)).isOne();
            statement.executeUpdate("""
                    INSERT INTO order_idempotency(owner_principal_id,idempotency_key,payload_hash,
                        hash_schema_version,response_code,response_payload,completed_at)
                    VALUES ('CUSTOMER-1','deterministic-reject',repeat('a',64),'test',409,
                            '{"error":"CONFLICT"}',clock_timestamp())
                    """);
            assertThat(count(statement, """
                    SELECT count(*) FROM order_idempotency WHERE idempotency_key='deterministic-reject'
                      AND order_id IS NULL AND response_code=409 AND response_payload->>'error'='CONFLICT'
                    """)).isOne();
            assertThatThrownBy(() -> statement.executeUpdate("""
                    INSERT INTO order_idempotency(owner_principal_id,idempotency_key,payload_hash,
                        hash_schema_version,response_code,response_payload,completed_at)
                    VALUES ('CUSTOMER-1','transient',repeat('a',64),'test',503,'{}',clock_timestamp())
                    """)).isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23514"));
            assertThatThrownBy(() -> statement.executeUpdate("""
                    UPDATE order_idempotency SET response_payload='{"changed":true}'
                    WHERE idempotency_key='deterministic-reject'
                    """)).isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23514"));
            assertThatThrownBy(() -> statement.executeUpdate("""
                    UPDATE payment_obligations SET current_attempt_id=
                        (SELECT current_attempt_id FROM payment_obligations WHERE order_id='ORD-unknown')
                    WHERE order_id='ORD-legacy'
                    """)).isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23503"));
            assertThatThrownBy(() -> statement.executeUpdate("""
                    UPDATE payment_obligations SET successful_attempt_id=
                        (SELECT current_attempt_id FROM payment_obligations WHERE order_id='ORD-unknown')
                    WHERE order_id='ORD-legacy'
                    """)).isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23503"));
            assertThatThrownBy(() -> statement.executeUpdate("""
                    INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,
                        request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation)
                    SELECT gen_random_uuid(),saga_id,operation,command_id,'different-key',
                        request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation
                    FROM saga_intents WHERE idempotency_key='capture-legacy'
                    """)).isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23505"));
            assertThatThrownBy(() -> statement.executeUpdate(
                    "UPDATE sagas SET branch='FORWARD' WHERE order_id='ORD-legacy'"))
                    .isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("23514"));
            statement.executeUpdate("UPDATE sagas SET branch='SUCCESS' WHERE order_id='ORD-legacy'");
            try (var row = statement.executeQuery("SELECT branch FROM sagas WHERE order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("SUCCESS");
            }
        }
    }

    private int count(Statement statement, String sql) throws SQLException {
        try (var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getInt(1);
        }
    }

    @Test
    void upgradesV009WithoutInferringDispatchGenerationOrGateDestination() throws Exception {
        String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).createSchemas(true);
        configuration.target(MigrationVersion.fromVersion("9")).load().migrate();
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.executeUpdate("""
                    INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,
                        reservation_id,correlation_id,created_at,updated_at,expire_at)
                    VALUES ('old','customer','client','store',100,'VND','res','corr',
                        clock_timestamp(),clock_timestamp(),clock_timestamp()+interval '15 minutes')
                    """);
            statement.executeUpdate("""
                    INSERT INTO sagas(saga_id,order_id,status,branch,current_operation)
                    VALUES (gen_random_uuid(),'old','RUNNING','SUCCESS','RESERVE')
                    """);
            statement.executeUpdate("""
                    INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                        saga_payload,payload_hash,hash_schema_version,issued_generation,status,dispatch_authorized_at)
                    SELECT gen_random_uuid(),saga_id,'RESERVE',gen_random_uuid(),'old-key','{}','{}',repeat('a',64),
                        'canonical-v1',7,'DISPATCH_AUTHORIZED',clock_timestamp() FROM sagas
                    """);
            statement.executeUpdate("""
                    INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                        saga_payload,payload_hash,hash_schema_version,issued_generation,status)
                    SELECT gen_random_uuid(),saga_id,'RELEASE',gen_random_uuid(),'legacy-key','{}','{}',repeat('b',64),
                        'legacy-pre-v006',0,'LEGACY_UNVERIFIED' FROM sagas
                    """);
            statement.executeUpdate("""
                    INSERT INTO gate_invocations(invocation_id,intent_id,target_transaction_id,generation,decision,
                        request_hash,claim_token_hash)
                    SELECT gen_random_uuid(),intent_id,'old-tx',7,'ACCEPTED',repeat('b',64),repeat('c',64)
                    FROM saga_intents WHERE idempotency_key='old-key'
                    """);
            configuration.target(MigrationVersion.fromVersion("10")).load().migrate();
            statement.executeUpdate("""
                    INSERT INTO verified_evidence(evidence_id, order_id, source_service, operation, entity_id,
                        evidence_version, intent_id, status, payload, payload_hash, hash_schema_version,
                        observed_at, command_id, command_payload_hash, evidence_hash, received_at)
                    SELECT 'abcdabcd-1234-4234-8234-123456789abc', 'old', 'inventory-service', 'RESERVE',
                        'res', '1', intent_id, 'RESERVED',
                        '{"_envelope":{"sourceService":"inventory-service","evidenceId":"legacy-wire"}}',
                        repeat('a',64), 'canonical-v1', now(), command_id, repeat('a',64), repeat('a',64), now()
                    FROM saga_intents WHERE idempotency_key='old-key'
                    """);
            statement.executeUpdate("""
                    INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,actor_id,action,evidence_ids,correlation_id,happened_at)
                    SELECT gen_random_uuid(),saga_id,order_id,'SYSTEM','test','PRE_V011',
                        ARRAY['abcdabcd-1234-4234-8234-123456789abc'::uuid],'legacy-fixture',now() FROM sagas WHERE order_id='old'
                    """);
            configuration.target(MigrationVersion.LATEST).load().migrate();
            assertThat(count(statement, """
                    SELECT count(*) FROM verified_evidence e JOIN saga_audit a ON e.evidence_id=ANY(a.evidence_ids)
                    WHERE a.action='PRE_V011' AND e.evidence_id='abcdabcd-1234-4234-8234-123456789abc'
                      AND e.payload->'_envelope'->>'evidenceId'='legacy-wire'
                    """)).isOne();
            assertThat(count(statement, """
                    SELECT count(*) FROM pg_indexes WHERE schemaname=current_schema()
                      AND indexname='verified_evidence_source_wire_id_uq'
                    """)).isOne();
            try (var rows = statement.executeQuery("""
                    SELECT idempotency_key,issued_generation,dispatch_generation,status FROM saga_intents
                    ORDER BY idempotency_key
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("status")).isEqualTo("LEGACY_UNVERIFIED");
                assertThat(rows.getObject("dispatch_generation")).isNull();
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong("issued_generation")).isEqualTo(7L);
                assertThat(rows.getString("status")).isEqualTo("DISPATCH_AUTHORIZED");
                assertThat(rows.getObject("dispatch_generation")).isNull();
            }
            try (var rows = statement.executeQuery("SELECT decision_id,destination_service,decision FROM gate_invocations")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getObject("decision_id")).isInstanceOf(UUID.class);
                assertThat(rows.getObject("destination_service")).isNull();
                assertThat(rows.getString("decision")).isEqualTo("ACCEPTED");
            }
        }
    }

    @Test
    void addsAttemptReplayAfterExistingMigrations() {
        String schema = "attempt_replay_" + UUID.randomUUID().toString().replace("-", "");
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).createSchemas(true);
        var target = MigrationVersion.fromVersion("11");
        var before = configuration.target(target).load();
        before.migrate();
        assertThat(before.info().current().getVersion()).isEqualTo(target);

        var after = configuration.target(MigrationVersion.LATEST).load();
        after.migrate();
        assertThat(after.info().current().getVersion()).isEqualTo(MigrationVersion.fromVersion("12"));
        after.validate();
    }

    @Test
    void freshMigrationCreatesCanonicalSchema() throws Exception {
        var schema = "fresh_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema)
                .createSchemas(true)
                .load()
                .migrate();

        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            try (var row = statement.executeQuery("SELECT count(*) FROM information_schema.tables "
                    + "WHERE table_schema=current_schema() AND table_name IN "
                    + "('users','payment_obligations','payment_attempts','saga_intents',"
                    + "'gate_invocations','verified_evidence','saga_obligations','saga_audit','order_idempotency','order_payment_attempt_requests')")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(10);
            }
            try (var row = statement.executeQuery("SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_schema=current_schema() AND "
                    + "((table_name='orders' AND column_name IN ('owner_principal_id','payment_method',"
                    + "'payment_consent_at','payment_consent_reference','consent_status')) "
                    + "OR (table_name='sagas' AND column_name IN ('claim_token','lease_until','generation',"
                    + "'forward_dispatch_open')) OR (table_name='saga_steps' AND column_name IN "
                    + "('intent_id','hash_schema_version','policy_version','saga_generation')) "
                    + "OR (table_name='verified_evidence' AND column_name IN "
                    + "('closure_id','closure_key','closure_generation','closure_closed_at','closure_effect_id')))")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(18);
            }
        }
    }
}
