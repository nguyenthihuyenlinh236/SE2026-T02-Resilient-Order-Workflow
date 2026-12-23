package com.example.orderworkflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

class PaymentEvidenceDeliveryMigrationTests {
    private static PostgreSQLContainer<?> postgres;
    private static String url;
    private static String username;
    private static String password;

    private DriverManagerDataSource database;
    private JdbcTemplate jdbc;
    private String schema;

    @BeforeAll
    static void connect() {
        url = System.getenv("PAYMENT_FIXTURE_JDBC");
        if (url != null) {
            username = System.getenv("PAYMENT_FIXTURE_USER");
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

    @AfterEach
    void dropFixtureSchema() {
        jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test
    void freshInstallEnforcesProofForeignKeyAndImmutableDeliveryIdentity() {
        migrations().load().migrate();
        UUID journal = seedProof("ORD-1");
        UUID other = seedProof("ORD-2");
        insertPending(journal, "original-correlation");

        assertSqlState("23503", () -> insertPending(UUID.randomUUID(), "other"));
        assertSqlState("23505", () -> insertPending(journal, "other"));
        assertSqlState("23514", () -> insertPending(other, "correlation with space"));
        assertSqlState("55000", () -> update(journal, "journal_id = '" + other + "'"));
        assertSqlState("55000", () -> update(journal, "correlation_id = 'changed'"));
        assertSqlState("55000", () -> update(journal, "created_at = created_at + interval '1 second'"));
        assertThat(jdbc.queryForObject("SELECT correlation_id FROM payment_evidence_delivery", String.class))
                .isEqualTo("original-correlation");
        assertThat(jdbc.queryForList("""
                SELECT indexname FROM pg_indexes WHERE schemaname = ? AND tablename = 'payment_evidence_delivery'
                """, String.class, schema)).contains("payment_evidence_delivery_due_idx",
                        "payment_evidence_delivery_expiry_idx");
        assertThat(jdbc.queryForObject("""
                SELECT delete_rule FROM information_schema.referential_constraints
                WHERE constraint_schema = ? AND constraint_name = 'payment_evidence_delivery_journal_id_fkey'
                """, String.class, schema)).isEqualTo("RESTRICT");
    }

    @Test
    void rejectsInvalidStateShapesAndDistinguishesPostReceiptFromGetConfirmation() {
        migrations().load().migrate();
        UUID journal = seedProof("ORD-1");
        insertPending(journal, "original-correlation");
        assertSqlState("23514", () -> update(journal, "next_attempt_at = NULL"));
        assertSqlState("23514", () -> update(journal, "next_action = NULL"));
        assertSqlState("23514", () -> update(journal, "attempt_count = 1"));
        assertSqlState("23514", () -> update(journal, "claim_token = gen_random_uuid()"));
        assertSqlState("23514", () -> update(journal, "lease_until = clock_timestamp()"));
        assertSqlState("23514", () -> update(journal, "receipt_disposition = 'ACCEPTED'"));

        String claimed = "state = 'IN_FLIGHT', next_attempt_at = NULL, attempt_count = 1,"
                + " last_attempt_at = clock_timestamp()";
        assertSqlState("23514", () -> update(journal, claimed + ", claim_token = gen_random_uuid()"));
        assertSqlState("23514", () -> update(journal, claimed + ", lease_until = clock_timestamp()"));
        update(journal, claimed + ", claim_token = gen_random_uuid(), lease_until = clock_timestamp()");
        String held = "state = 'HELD', claim_token = NULL, lease_until = NULL";
        assertSqlState("23514", () -> update(journal, held));
        assertSqlState("23514", () -> update(journal, held + ", last_failure_code = 'untrusted text'"));
        update(journal, held + ", last_failure_code = 'GET_INVALID_PROOF'");

        String delivered = "state = 'DELIVERED', next_action = NULL, completed_at = clock_timestamp(),"
                + " receipt_received_at = clock_timestamp()";
        assertSqlState("23514", () -> update(journal, delivered + ", confirmation_source = 'POST'"));
        assertSqlState("23514", () -> update(journal,
                delivered + ", confirmation_source = 'GET', receipt_disposition = 'DUPLICATE'"));
        update(journal, delivered + ", confirmation_source = 'GET'");
        UUID post = seedProof("ORD-2");
        insertPending(post, "post-correlation");
        update(post, delivered + ", next_attempt_at = NULL, attempt_count = 1, last_attempt_at = clock_timestamp(),"
                + " confirmation_source = 'POST', receipt_disposition = 'DUPLICATE'");
        assertThat(jdbc.queryForList("SELECT confirmation_source FROM payment_evidence_delivery", String.class))
                .containsExactlyInAnyOrder("GET", "POST");
    }

    @Test
    void upgradeFromV008PreservesCommittedJournalAndProofWithoutBackfill() {
        migrations().target("008").load().migrate();
        UUID journal = seedProof("ORD-1");
        var journalBefore = jdbc.queryForMap("SELECT * FROM operation_journal WHERE journal_id = ?", journal);
        var proof = jdbc.queryForMap("SELECT * FROM payment_journal_proof_history WHERE journal_id = ?", journal);

        assertThat(migrations().target("009").load().migrate().migrationsExecuted).isOne();

        assertThat(jdbc.queryForMap("SELECT * FROM operation_journal WHERE journal_id = ?", journal))
                .isEqualTo(journalBefore);
        assertThat(jdbc.queryForMap("SELECT * FROM payment_journal_proof_history WHERE journal_id = ?", journal))
                .isEqualTo(proof);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
    }

    @Test
    void upgradeToSharedNamespacePreservesLegacyProofAndPendingDelivery() {
        migrations().target("009").load().migrate();
        UUID journal = seedProof("UPGRADE");
        insertLegacy(journal, "upgrade-b0");
        String snapshot = """
                SELECT to_jsonb(j)::text AS journal,to_jsonb(p)::text AS proof,to_jsonb(d)::text AS delivery
                FROM operation_journal j JOIN payment_journal_proof_history p USING(journal_id)
                JOIN payment_evidence_delivery d USING(journal_id) WHERE journal_id=?
                """;
        var before = jdbc.queryForMap(snapshot, journal);
        migrations().target("011").load().migrate();
        assertThat(jdbc.queryForMap(snapshot, journal)).isEqualTo(before);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_proof_versions v JOIN payment_journal_proof_history p
                USING(intent_id,command_id,attempt_id,resource_version,evidence_id)
                """, Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_bindings", Integer.class)).isZero();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO payment_closure_proof_history
                    (intent_id,command_id,attempt_id,resource_version,evidence_id,snapshot)
                SELECT intent_id,command_id,attempt_id,resource_version,'COLLISION','{}'::jsonb
                FROM payment_journal_proof_history WHERE journal_id=?
                """, journal)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(jdbc.queryForMap(snapshot, journal)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_closure_proof_history", Integer.class)).isZero();
        // A V009 writer still inserts through the database trigger after cutover.
        seedProof("OLD-WRITER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_proof_versions", Integer.class)).isEqualTo(2);
    }

    @Test
    void upgradeToV013PreservesCaptureHistory() {
        migrations().target("012").load().migrate();
        UUID journal = seedProof("B2-UPGRADE");
        insertPending(journal, "b2-upgrade");

        var journalBefore = jdbc.queryForMap(
                "SELECT * FROM operation_journal WHERE journal_id=?", journal);
        var proofBefore = jdbc.queryForMap(
                "SELECT * FROM payment_journal_proof_history WHERE journal_id=?", journal);
        var versionsBefore = jdbc.queryForList(
                "SELECT * FROM payment_proof_versions ORDER BY evidence_id");
        var deliveryBefore = jdbc.queryForMap(
                "SELECT * FROM payment_evidence_delivery WHERE journal_id=?", journal);

        assertThat(migrations().target("013").load().migrate()
                .migrationsExecuted).isOne();

        assertThat(jdbc.queryForMap(
                "SELECT * FROM operation_journal WHERE journal_id=?", journal))
                .isEqualTo(journalBefore);
        assertThat(jdbc.queryForMap(
                "SELECT * FROM payment_journal_proof_history WHERE journal_id=?", journal))
                .isEqualTo(proofBefore);
        assertThat(jdbc.queryForList(
                "SELECT * FROM payment_proof_versions ORDER BY evidence_id"))
                .isEqualTo(versionsBefore);
        assertThat(jdbc.queryForMap(
                "SELECT * FROM payment_evidence_delivery WHERE journal_id=?", journal))
                .isEqualTo(deliveryBefore);

        migrations().target("013").load().validate();
        seedProof("B2-AFTER-UPGRADE");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_proof_versions", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void freshV013PreservesOperationAndAppendOnlyGuards() {
        migrations().target("013").load().migrate();

        String definition = jdbc.queryForObject("""
                SELECT pg_get_constraintdef(oid)
                FROM pg_constraint
                WHERE conrelid = 'payment_journal_proof_history'::regclass
                  AND conname = 'payment_journal_proof_history_operation_check'
                """, String.class);

        assertThat(definition).contains("'CAPTURE'", "'REFUND'");

        UUID journal = seedProof("B2-FRESH");

        assertSqlState("23514", () -> jdbc.update(
                "UPDATE payment_journal_proof_history SET operation='REFUND' WHERE journal_id=?",
                journal));
        assertSqlState("23514", () -> jdbc.update(
                "DELETE FROM payment_journal_proof_history WHERE journal_id=?",
                journal));
        var proofBefore = jdbc.queryForMap(
                "SELECT * FROM payment_journal_proof_history WHERE journal_id=?", journal);
        var versionsBefore = jdbc.queryForList(
                "SELECT * FROM payment_proof_versions ORDER BY evidence_id");

        assertThatThrownBy(() -> jdbc.execute(
                "TRUNCATE payment_journal_proof_history"))
                .rootCause().isInstanceOfSatisfying(SQLException.class, error -> {
                    assertThat(error.getSQLState()).isEqualTo("0A000");
                    assertThat(error.getMessage()).contains("foreign key");
                });

        assertThatThrownBy(() -> jdbc.execute(
                "TRUNCATE payment_journal_proof_history CASCADE"))
                .rootCause().isInstanceOfSatisfying(SQLException.class, error -> {
                    assertThat(error.getSQLState()).isEqualTo("23514");
                    assertThat(error.getMessage()).contains("Payment history is append-only");
                });

        assertThat(jdbc.queryForMap(
                "SELECT * FROM payment_journal_proof_history WHERE journal_id=?", journal))
                .isEqualTo(proofBefore);
        assertThat(jdbc.queryForList(
                "SELECT * FROM payment_proof_versions ORDER BY evidence_id"))
                .isEqualTo(versionsBefore);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_proof_versions", Integer.class))
                .isOne();
    }


    private FluentConfiguration migrations() {
        return Flyway.configure().dataSource(database).defaultSchema(schema);
    }

    private UUID seedProof(String order) {
        UUID journal = UUID.randomUUID();
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        String account = "ACCT-" + order;
        String principal = "OWNER-" + order;
        String payment = "PAY-" + order;
        String key = "capture:" + order + ":v1";
        String snapshot = """
                {"paymentId":"%s","reasonCode":"INSUFFICIENT_FUNDS","debitEvidence":"NO_DEBIT","retryable":true}
                """.formatted(payment);

        jdbc.update("INSERT INTO mock_accounts(account_id, principal_id, currency, balance) VALUES (?, ?, 'VND', 50)",
                account, principal);
        jdbc.update("""
                INSERT INTO payment_obligations(obligation_id, order_id, owner_principal_id, account_id, amount,
                    currency, status)
                VALUES (?, ?, ?, ?, 100, 'VND', 'ACTIVE')
                """, obligation, order, principal, account);
        jdbc.update("""
                INSERT INTO payment_attempts(attempt_id, payment_id, obligation_id, ordinal, command_id, intent_id,
                    idempotency_key, payload_hash, hash_schema_version, amount, currency, status, reason_code,
                    retryable, debit_evidence, completed_at)
                VALUES (?, ?, ?, 1, ?, ?, ?, repeat('a', 64), 'canonical-v1', 100, 'VND', 'FAILED',
                    'INSUFFICIENT_FUNDS', true, 'NO_DEBIT', clock_timestamp())
                """, attempt, payment, obligation, command, intent, key);
        jdbc.update("""
                INSERT INTO operation_journal(journal_id, owner_service, operation, command_id, intent_id,
                    target_transaction_id, idempotency_key, request_hash, hash_schema_version,
                    response_snapshot, final_status)
                VALUES (?, 'payment-service', 'CAPTURE', ?, ?, ?, ?, repeat('a', 64), 'canonical-v1',
                    CAST(? AS jsonb), 'FAILED')
                """, journal, command, intent, UUID.randomUUID().toString(), key, snapshot);
        jdbc.update("""
                INSERT INTO payment_journal_proof_history(journal_id, intent_id, command_id, operation, attempt_id,
                    resource_version, evidence_id, observed_at, evidence_hash, result)
                SELECT journal_id, intent_id, command_id, operation, ?, 1, ?, completed_at,
                    repeat('b', 64), response_snapshot - 'reasonCode'
                FROM operation_journal WHERE journal_id = ?
                """, attempt, UUID.randomUUID().toString(), journal);
        return journal;
    }

    @Test
    void upgradePreservesAllFourLifecycleStatesExactly() {
        migrations().target("011").load().migrate();
        for (String state : new String[]{"PENDING","IN_FLIGHT","DELIVERED","HELD"}) {
            UUID journal = seedProof(state);
            insertLegacy(journal, state);
            if ("PENDING".equals(state)) continue;
            String transition = "state='" + state + "',next_attempt_at=NULL,attempt_count=3,last_attempt_at=clock_timestamp()";
            update(journal, transition + switch (state) {
                case "IN_FLIGHT" -> ",claim_token=gen_random_uuid(),lease_until=clock_timestamp()";
                case "DELIVERED" -> ",next_action=NULL,completed_at=clock_timestamp(),confirmation_source='POST',"
                        + "receipt_received_at=clock_timestamp(),receipt_disposition='ACCEPTED'";
                default -> ",last_failure_code='POST_CONFLICT'";
            });
        }
        var before = jdbc.queryForList("SELECT to_jsonb(d)::text FROM payment_evidence_delivery d ORDER BY journal_id", String.class);
        migrations().load().migrate();
        assertThat(jdbc.queryForList("""
                SELECT (to_jsonb(d)-'delivery_id'-'closure_original_intent_id'-'closure_resource_version')::text
                FROM payment_evidence_delivery d WHERE delivery_id=journal_id ORDER BY journal_id
                """, String.class)).isEqualTo(before);
    }

    @Test
    void onlyOneCompleteImmutableProofReferenceIsAllowed() {
        migrations().target("011").load().migrate();
        UUID original = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_closure_proof_history(intent_id,command_id,attempt_id,resource_version,evidence_id,snapshot)
                VALUES (?,gen_random_uuid(),gen_random_uuid(),1,'migration-test','{}'::jsonb)
                """, original);
        migrations().load().migrate();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery", Integer.class)).isZero();
        String insert = """
                INSERT INTO payment_evidence_delivery(delivery_id,journal_id,closure_original_intent_id,
                    closure_resource_version,correlation_id,state,next_action,next_attempt_at)
                VALUES (?,?,?,?, 'trace','PENDING','POST',clock_timestamp())
                """;
        UUID delivery = UUID.randomUUID();
        jdbc.update(insert, delivery, null, original, 1);
        assertSqlState("23505", () -> jdbc.update(insert, UUID.randomUUID(), null, original, 1));
        assertSqlState("23503", () -> jdbc.update(insert, UUID.randomUUID(), null, original, 2));
        assertSqlState("23514", () -> jdbc.update(insert, UUID.randomUUID(), null, original, null));
        assertSqlState("23514", () -> jdbc.update(insert, UUID.randomUUID(), null, null, 1));
        assertSqlState("23514", () -> jdbc.update(insert, UUID.randomUUID(), null, null, null));
        UUID journal = seedProof("BOTH");
        assertSqlState("23514", () -> jdbc.update(insert, journal, journal, original, 1));
        for (String mutation : new String[]{"delivery_id=gen_random_uuid()", "closure_resource_version=2",
                "closure_original_intent_id=gen_random_uuid()"}) {
            assertSqlState("55000", () -> jdbc.update("UPDATE payment_evidence_delivery SET " + mutation));
        }
    }
    private void insertPending(UUID journal, String correlation) {
        jdbc.update("""
                INSERT INTO payment_evidence_delivery(delivery_id,journal_id,correlation_id,state,next_action,next_attempt_at)
                VALUES (?, ?, ?, 'PENDING', 'POST', clock_timestamp())
                """, journal, journal, correlation);
    }

    private void insertLegacy(UUID journal, String correlation) {
        jdbc.update("""
                INSERT INTO payment_evidence_delivery(journal_id, correlation_id, state, next_action, next_attempt_at)
                VALUES (?, ?, 'PENDING', 'POST', clock_timestamp())
                """, journal, correlation);
    }

    private void update(UUID journal, String assignment) {
        jdbc.update("UPDATE payment_evidence_delivery SET " + assignment + " WHERE journal_id = ?", journal);
    }

    private static void assertSqlState(String state, Runnable work) {
        assertThatThrownBy(work::run).rootCause().isInstanceOfSatisfying(SQLException.class,
                error -> assertThat(error.getSQLState()).isEqualTo(state));
    }
}
