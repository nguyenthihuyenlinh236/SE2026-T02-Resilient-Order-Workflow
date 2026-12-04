package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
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
    void upgradesV001OrdersWithoutInventingRemoteEvidenceOrLosingData() throws Exception {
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
                assertThat(row.getString("owner_principal_id")).isEqualTo("CUSTOMER-1");
                assertThat(row.getString("consent_status")).isEqualTo("LEGACY_UNVERIFIED");
            }
            try (var row = statement.executeQuery("SELECT s.status,s.branch,s.claim_token,s.generation,"
                    + "st.status,st.request_payload,st.saga_payload,i.payload_hash,i.hash_schema_version "
                    + "FROM sagas s JOIN saga_steps st ON st.saga_id=s.saga_id "
                    + "JOIN saga_intents i ON i.intent_id=st.intent_id WHERE s.order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("RUNNING");
                assertThat(row.getString(2)).isEqualTo("EXPIRY");
                assertThat(row.getObject(3, UUID.class)).isEqualTo(legacyClaim);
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
            statement.executeUpdate("UPDATE sagas SET branch='FORWARD' WHERE order_id='ORD-legacy'");
            try (var row = statement.executeQuery("SELECT branch FROM sagas WHERE order_id='ORD-legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("SUCCESS");
            }
        }
    }

    @Test
    void freshMigrationCreatesCanonicalSchemaAndNormalizesLegacyBranchInput() throws Exception {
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
                    + "'gate_invocations','verified_evidence','saga_obligations','saga_audit')")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(8);
            }
            try (var row = statement.executeQuery("SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_schema=current_schema() AND "
                    + "((table_name='orders' AND column_name IN ('owner_principal_id','payment_method',"
                    + "'payment_consent_at','payment_consent_reference','consent_status')) "
                    + "OR (table_name='sagas' AND column_name IN ('claim_token','lease_until','generation',"
                    + "'forward_dispatch_open')) OR (table_name='saga_steps' AND column_name IN "
                    + "('intent_id','hash_schema_version','policy_version','saga_generation')))")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(13);
            }
        }
    }
}
