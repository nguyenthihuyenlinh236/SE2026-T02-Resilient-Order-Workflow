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


    @Test
    void freshV014DoesNotProvisionDemoAdmission() {
        migrations().load().migrate();
        migrations().load().validate();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_sessions",
                Integer.class)).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();

        seedProof("STATIC-AFTER-V014");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_journal_proof_history",
                Integer.class)).isOne();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();
    }

    @Test
    void upgradeFromV013PreservesHistoryWithoutDemoBackfill() {
        migrations().target("013").load().migrate();

        UUID journal = seedProof("D01-UPGRADE");
        insertPending(journal, "d01-upgrade");

        String snapshot = """
                SELECT to_jsonb(j)::text AS journal,
                       to_jsonb(p)::text AS proof,
                       to_jsonb(d)::text AS delivery
                FROM operation_journal j
                JOIN payment_journal_proof_history p USING(journal_id)
                JOIN payment_evidence_delivery d USING(journal_id)
                WHERE journal_id=?
                """;

        var before = jdbc.queryForMap(snapshot, journal);
        var versions = jdbc.queryForList(
                "SELECT * FROM payment_proof_versions ORDER BY evidence_id");

        assertThat(migrations().target("015").load()
                .migrate().migrationsExecuted).isEqualTo(2);

        migrations().load().validate();

        assertThat(jdbc.queryForMap(snapshot, journal))
                .isEqualTo(before);

        assertThat(jdbc.queryForList(
                "SELECT * FROM payment_proof_versions ORDER BY evidence_id"))
                .isEqualTo(versions);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_sessions",
                Integer.class)).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();
    }

    @Test
    void demoSessionRejectsInvalidCapWildcardAndReset() {
        migrations().load().migrate();

        for (int cap : new int[]{-1, 0, 101}) {
            assertSqlState("23514", () ->
                    insertDemoSession(UUID.randomUUID(), "OWNER-D01", cap));
        }

        assertSqlState("23514", () ->
                insertDemoSession(UUID.randomUUID(), "*", 1));

        UUID session = UUID.randomUUID();
        insertDemoSession(session, "OWNER-D01", 1);

        assertSqlState("23505", () ->
                insertDemoSession(UUID.randomUUID(), "OWNER-D01", 1));

        assertSqlState("23514", () -> jdbc.update(
                "UPDATE payment_demo_sessions SET max_attempts=2"));

        assertSqlState("23514", () -> jdbc.update(
                "DELETE FROM payment_demo_sessions"));

        assertThat(jdbc.queryForObject(
                "SELECT max_attempts FROM payment_demo_sessions",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void demoAdmissionRequiresExactAttemptObligationAndProof() {
        migrations().load().migrate();

        UUID journal = seedProof("D01");
        UUID session = UUID.randomUUID();

        insertDemoSession(session, "OWNER-D01", 1);

        assertSqlState("23514", () ->
                insertDemoAdmission(session, journal, 0, null));

        assertSqlState("23514", () ->
                insertDemoAdmission(session, journal, 2, null));

        assertSqlState("23503", () ->
                insertDemoAdmission(session, journal, 1, "WRONG-ORDER"));

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();

        insertDemoAdmission(session, journal, 1, null);

        assertThat(jdbc.queryForObject(
                "SELECT operation FROM payment_demo_capture_admissions",
                String.class)).isEqualTo("CAPTURE");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isOne();

        assertSqlState("23505", () ->
                insertDemoAdmission(session, journal, 1, null));

        assertSqlState("23514", () -> jdbc.update(
                "UPDATE payment_demo_capture_admissions SET admission_slot=1"));

        assertSqlState("23514", () -> jdbc.update(
                "DELETE FROM payment_demo_capture_admissions"));

        assertSqlState("23514", () -> jdbc.execute(
                "TRUNCATE payment_demo_capture_admissions"));
    }

    @Test
    void demoAdmissionRejectsWrongPrincipalAndSession() {
        migrations().load().migrate();

        UUID journal = seedProof("D01");
        UUID session = UUID.randomUUID();

        insertDemoSession(session, "OTHER-OWNER", 1);

        assertSqlState("23503", () ->
                insertDemoAdmission(session, journal, 1, null));

        assertSqlState("23503", () ->
                insertDemoAdmission(UUID.randomUUID(), journal, 1, null));

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();
    }

    @Test
    void demoAdmissionRejectsEachMismatchedIdentityIndependently() {
        migrations().load().migrate();

        UUID journal = seedProof("D01");
        UUID otherJournal = seedProof("OTHER");
        UUID session = UUID.randomUUID();

        insertDemoSession(session, "OWNER-D01", 1);

        var identity = jdbc.queryForMap("""
                SELECT o.order_id, o.obligation_id, o.owner_principal_id,
                       a.attempt_id, a.ordinal, a.intent_id,
                       a.command_id, a.payload_hash
                FROM payment_journal_proof_history p
                JOIN payment_attempts a USING(attempt_id)
                JOIN payment_obligations o USING(obligation_id)
                WHERE p.journal_id=?
                """, journal);

        var mutations = java.util.Map.<String, Object>of(
                "attempt_id", UUID.randomUUID(),
                "obligation_id", UUID.randomUUID(),
                "intent_id", UUID.randomUUID(),
                "command_id", UUID.randomUUID(),
                "journal_id", otherJournal,
                "ordinal", 2,
                "payload_hash", "c".repeat(64),
                "order_id", "WRONG-ORDER");

        for (var mutation : mutations.entrySet()) {
            var candidate = new java.util.HashMap<String, Object>(identity);
            candidate.put("journal_id", journal);
            candidate.put(mutation.getKey(), mutation.getValue());

            assertSqlState("23503", () -> jdbc.update("""
                    INSERT INTO payment_demo_capture_admissions(
                        session_id, principal_id, max_attempts,
                        admission_slot, order_id, obligation_id,
                        attempt_id, journal_id, intent_id,
                        command_id, ordinal, payload_hash)
                    VALUES (?, ?, 1, 1, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, session,
                    candidate.get("owner_principal_id"),
                    candidate.get("order_id"),
                    candidate.get("obligation_id"),
                    candidate.get("attempt_id"),
                    candidate.get("journal_id"),
                    candidate.get("intent_id"),
                    candidate.get("command_id"),
                    candidate.get("ordinal"),
                    candidate.get("payload_hash")));

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_demo_capture_admissions",
                    Integer.class))
                    .as("Rejected mutation: %s", mutation.getKey())
                    .isZero();
        }

        insertDemoAdmission(session, journal, 1, null);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isOne();
    }

    @Test
    void rolledBackAdmissionDoesNotConsumeSlot() {
        migrations().load().migrate();

        UUID session = UUID.randomUUID();
        UUID journal = seedProof("D01");

        insertDemoSession(session, "OWNER-D01", 1);

        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.support.JdbcTransactionManager(database));

        tx.executeWithoutResult(status -> {
            insertDemoAdmission(session, journal, 1, null);

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_demo_capture_admissions",
                    Integer.class)).isOne();

            status.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();

        insertDemoAdmission(session, journal, 1, null);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isOne();
    }

    @Test
    void deferredProofForeignKeyRejectsCommitWithoutProof() {
        migrations().load().migrate();

        UUID session = UUID.randomUUID();
        UUID journal = seedProof("D01");

        insertDemoSession(session, "OWNER-D01", 1);

        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.support.JdbcTransactionManager(database));

        UUID missingProof = UUID.randomUUID();

        assertSqlState("23503", () -> tx.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO payment_demo_capture_admissions(
                        session_id, principal_id, max_attempts,
                        admission_slot, order_id, obligation_id,
                        attempt_id, journal_id, intent_id,
                        command_id, ordinal, payload_hash)
                    SELECT ?, o.owner_principal_id, 1, 1,
                           o.order_id, o.obligation_id, a.attempt_id,
                           ?, a.intent_id, a.command_id,
                           a.ordinal, a.payload_hash
                    FROM payment_journal_proof_history p
                    JOIN payment_attempts a USING(attempt_id)
                    JOIN payment_obligations o USING(obligation_id)
                    WHERE p.journal_id=?
                    """, session, missingProof, journal);

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_demo_capture_admissions",
                    Integer.class)).isOne();
        }));

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_demo_capture_admissions",
                Integer.class)).isZero();

        insertDemoAdmission(session, journal, 1, null);
    }

    @Test
    void concurrentDistinctAttemptsCannotExceedSessionCap() throws Exception {
        migrations().load().migrate();

        UUID session = UUID.randomUUID();
        String principal = "OWNER-RACE";
        String account = "ACCT-RACE";

        UUID first = seedProof("RACE-1", principal, account, true);
        UUID second = seedProof("RACE-2", principal, account, false);

        insertDemoSession(session, principal, 1);

        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.support.JdbcTransactionManager(database));
        tx.setTimeout(20);

        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var secondPid = new java.util.concurrent.CompletableFuture<Integer>();

        var outcome = new java.util.concurrent.CompletableFuture<String>();
        try {
            tx.executeWithoutResult(status -> {
                int firstPid = jdbc.queryForObject(
                        "SELECT pg_backend_pid()", Integer.class);

                insertDemoAdmission(session, first, 1, null);

                executor.submit(() -> {
                    try {
                        tx.executeWithoutResult(otherStatus -> {
                            jdbc.execute("SET LOCAL lock_timeout = '15s'");

                            secondPid.complete(jdbc.queryForObject(
                                    "SELECT pg_backend_pid()", Integer.class));

                            insertDemoAdmission(session, second, 1, null);
                        });
                        outcome.complete("UNEXPECTED_SUCCESS");
                    } catch (Exception error) {
                        Throwable cause = error;
                        while (cause != null) {
                            if (cause instanceof SQLException sql) {
                                outcome.complete(sql.getSQLState());
                                return;
                            }
                            cause = cause.getCause();
                        }
                        outcome.completeExceptionally(error);
                    }
                });

                try {
                    int pid = secondPid.get(
                            5, java.util.concurrent.TimeUnit.SECONDS);

                    assertThat(pid).isNotEqualTo(firstPid);

                    boolean blocked = false;
                    long deadline = System.nanoTime()
                            + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

                    while (System.nanoTime() < deadline) {
                        blocked = Boolean.TRUE.equals(jdbc.queryForObject(
                                "SELECT ? = ANY(pg_blocking_pids(?))",
                                Boolean.class, firstPid, pid));

                        if (blocked) break;
                        Thread.sleep(25);
                    }

                    assertThat(blocked)
                            .as("Second transaction waits on first transaction")
                            .isTrue();
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            });

            assertThat(outcome.get(20, java.util.concurrent.TimeUnit.SECONDS))
                    .isEqualTo("23505");

            executor.shutdown();

            assertThat(executor.awaitTermination(
                    20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_demo_capture_admissions",
                    Integer.class)).isOne();

            assertThat(jdbc.queryForObject(
                    "SELECT journal_id FROM payment_demo_capture_admissions",
                    UUID.class)).isEqualTo(first);

            assertSqlState("23505", () ->
                    insertDemoAdmission(session, second, 1, null));

            assertSqlState("23514", () ->
                    insertDemoAdmission(session, second, 2, null));
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(
                    20, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void demoAdmissionRejectsEachMismatchedJournalIdentity() {
        migrations().load().migrate();

        UUID journal = seedProof("D01-JOURNAL");
        UUID session = UUID.randomUUID();

        insertDemoSession(session, "OWNER-D01-JOURNAL", 1);

        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.support.JdbcTransactionManager(database));

        var mutations = java.util.Map.<String, Object>of(
                "operation", "REFUND",
                "intent_id", UUID.randomUUID(),
                "command_id", UUID.randomUUID(),
                "request_hash", "c".repeat(64));

        for (var mutation : mutations.entrySet()) {
            assertSqlState("23503", () -> tx.executeWithoutResult(status -> {
                jdbc.execute("""
                        ALTER TABLE operation_journal
                        DISABLE TRIGGER payment_operation_journal_append_only
                        """);

                assertThat(jdbc.update(
                        "UPDATE operation_journal SET "
                        + mutation.getKey() + " = ? WHERE journal_id = ?",
                        mutation.getValue(), journal)).isOne();

                // Transaction rollback restores the trigger state.
                // Do not issue DDL with pending deferred FK events.

                insertDemoAdmission(session, journal, 1, null);

                // Force the new deferred FK to validate before commit.
                jdbc.execute("""
                        SET CONSTRAINTS
                        payment_demo_admission_journal_fk IMMEDIATE
                        """);
            }));

            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM payment_demo_capture_admissions
                    """, Integer.class)).isZero();
        }

        // All corrupt test mutations rolled back; exact identity still works.
        insertDemoAdmission(session, journal, 1, null);

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_demo_capture_admissions
                """, Integer.class)).isOne();
    }

    private void insertDemoSession(UUID session, String principal, int cap) {
        jdbc.update("""
                INSERT INTO payment_demo_sessions(
                    session_id, principal_id, max_attempts)
                VALUES (?, ?, ?)
                """, session, principal, cap);
    }

    private void insertDemoAdmission(
            UUID session, UUID journal, int slot, String wrongOrder) {

        jdbc.update("""
                INSERT INTO payment_demo_capture_admissions(
                    session_id, principal_id, max_attempts,
                    admission_slot, order_id, obligation_id,
                    attempt_id, journal_id, intent_id,
                    command_id, ordinal, payload_hash)
                SELECT ?, o.owner_principal_id, 1, ?,
                       COALESCE(CAST(? AS varchar), o.order_id),
                       o.obligation_id, a.attempt_id,
                       p.journal_id, a.intent_id,
                       a.command_id, a.ordinal, a.payload_hash
                FROM payment_journal_proof_history p
                JOIN payment_attempts a USING(attempt_id)
                JOIN payment_obligations o USING(obligation_id)
                WHERE p.journal_id=?
                """, session, slot, wrongOrder, journal);
    }

    private FluentConfiguration migrations() {
        return Flyway.configure().dataSource(database).defaultSchema(schema);
    }

    private UUID seedProof(String order) {
        return seedProof(order, "OWNER-" + order, "ACCT-" + order, true);
    }

    private UUID seedProof(
            String order, String principal, String account, boolean createAccount) {
        UUID journal = UUID.randomUUID();
        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        String payment = "PAY-" + order;
        String key = "capture:" + order + ":v1";
        String snapshot = """
                {"paymentId":"%s","reasonCode":"INSUFFICIENT_FUNDS","debitEvidence":"NO_DEBIT","retryable":true}
                """.formatted(payment);

        if (createAccount) {
            jdbc.update("INSERT INTO mock_accounts(account_id, principal_id, currency, balance) VALUES (?, ?, 'VND', 50)",
                    account, principal);
        }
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
