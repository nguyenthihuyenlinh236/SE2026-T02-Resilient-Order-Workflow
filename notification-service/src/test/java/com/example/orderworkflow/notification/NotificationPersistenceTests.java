package com.example.orderworkflow.notification;

import static com.example.orderworkflow.notification.QuarantineProbeFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest
@Testcontainers
class NotificationPersistenceTests {
    private static final String APP = "notification_app";
    private static final String MIGRATOR = "notification_migrator";
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    private static final String MIGRATOR_PASSWORD = UUID.randomUUID().toString();
    private static final OffsetDateTime RECEIVED = OffsetDateTime.parse("2026-12-07T01:00:00Z");
    // Explicit test-only timestamps; production does not have an approved window.
    private static final OffsetDateTime FIXTURE_RETAIN_UNTIL = OffsetDateTime.parse("2026-12-08T01:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("notification_db")
            .withPassword(UUID.randomUUID().toString());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE ROLE " + APP + " LOGIN PASSWORD '" + APP_PASSWORD + "'");
            statement.execute("CREATE ROLE " + MIGRATOR + " LOGIN PASSWORD '" + MIGRATOR_PASSWORD + "'");
            statement.execute("REVOKE CONNECT ON DATABASE notification_db FROM PUBLIC");
            statement.execute("GRANT CONNECT ON DATABASE notification_db TO " + APP);
            statement.execute("GRANT CONNECT, CREATE ON DATABASE notification_db TO " + MIGRATOR);
        }
        registry.add("POSTGRES_HOST", POSTGRES::getHost);
        registry.add("POSTGRES_PORT", POSTGRES::getFirstMappedPort);
        registry.add("NOTIFICATION_DB_USER", () -> APP);
        registry.add("NOTIFICATION_DB_PASSWORD", () -> APP_PASSWORD);
        registry.add("NOTIFICATION_MIGRATION_USER", () -> MIGRATOR);
        registry.add("NOTIFICATION_MIGRATION_PASSWORD", () -> MIGRATOR_PASSWORD);
    }

    @Autowired InboxRepository inbox;
    @Autowired QuarantineRepository quarantine;
    @Autowired JdbcClient jdbc;
    @Autowired Flyway flyway;
    @Autowired TaskRepository tasks;
    @Autowired NotificationIntakeService intake;
    @Autowired PlatformTransactionManager transactions;

    private static final String SIGNATURE =
            "notification.probe_quarantine_reference(text,text,bigint,text,integer,text,jsonb,uuid)";

    @Test
    void probePrivilegesOnFreshSchema() throws SQLException {
        assertThat(jdbc.sql("""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'notification' AND proname = 'probe_quarantine_reference'
                """).query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("""
                SELECT pg_get_userbyid(proowner) = 'notification_migrator' AND prosecdef
                  AND prorettype = 'smallint'::regtype AND proconfig @> ARRAY['search_path=pg_catalog, pg_temp']
                  AND NOT EXISTS (SELECT FROM aclexplode(proacl) WHERE grantee = 0)
                  AND has_function_privilege(current_user, p.oid, 'EXECUTE')
                FROM pg_proc p WHERE p.oid = ?::regprocedure
                """).param(SIGNATURE).query(Boolean.class).single()).isTrue();
        for (String privilege : List.of("SELECT", "UPDATE", "DELETE", "TRUNCATE", "INSERT")) {
            assertThat(jdbc.sql("SELECT has_table_privilege(current_user,'notification.notification_quarantine',?)")
                    .param(privilege).query(Boolean.class).single()).isEqualTo(privilege.equals("INSERT"));
        }
        try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var s = admin.createStatement()) {
            s.execute("CREATE ROLE untrusted_probe NOLOGIN");
            s.execute("GRANT USAGE ON SCHEMA notification TO untrusted_probe");
            s.execute("SET ROLE untrusted_probe");
            assertThatThrownBy(() -> s.execute("""
                    SELECT notification.probe_quarantine_reference(NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL)
                    """)).isInstanceOf(SQLException.class).extracting("SQLState").isEqualTo("42501");
        }
    }

    @Test
    void probeUpgradePreservesV004HistoryAndRows() throws SQLException {
        String url = POSTGRES.getJdbcUrl().replace("/notification_db", "/notification_probe_upgrade");
        try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var s = admin.createStatement()) {
            s.execute("CREATE DATABASE notification_probe_upgrade OWNER notification_migrator");
        }
        var cfg = Flyway.configure().dataSource(url, MIGRATOR, MIGRATOR_PASSWORD).defaultSchema("notification");
        assertThat(cfg.target("004").load().migrate().migrationsExecuted).isEqualTo(4);
        var db = JdbcClient.create(new DriverManagerDataSource(url, MIGRATOR, MIGRATOR_PASSWORD));
        db.sql("""
                INSERT INTO notification.notification_quarantine
                    (quarantine_id, reason, raw_body_ref, encrypted_raw_body, fingerprint, byte_size,
                     amqp_metadata, observed_at, recorded_at, retain_until)
                SELECT gen_random_uuid(), 'OVERSIZED', ref, bytes, repeat('a',64), 1, '{}', now(), now(), now()+interval '1 day'
                FROM (VALUES ('legacy',null::bytea),(NULL,'a'::bytea)) AS v(ref,bytes)
                """).update();
        String rows = "SELECT to_jsonb(q)::text FROM notification.notification_quarantine q ORDER BY quarantine_id";
        String sums = "SELECT checksum FROM notification.flyway_schema_history WHERE success AND version <= '004' ORDER BY version";
        var before = db.sql(rows).query(String.class).list();
        var history = db.sql(sums).query(Integer.class).list();
        assertThat(history).hasSize(4);
        assertThat(before).hasSize(2);
        var latest = cfg.target("latest").load();
        assertThat(latest.migrate().migrationsExecuted).isOne();
        latest.validate();
        assertThat(db.sql("""
                SELECT version FROM notification.flyway_schema_history
                WHERE success AND type = 'SQL' ORDER BY installed_rank
                """).query(String.class).list()).containsExactly("001", "002", "003", "004", "005");
        assertThat(db.sql(rows).query(String.class).list()).isEqualTo(before);
        assertThat(db.sql(sums).query(Integer.class).list()).isEqualTo(history);
    }

    private static Connection appConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), APP, APP_PASSWORD);
    }

    @Test
    void probeGoldenVectorAcrossCommitRollbackAndTempShadow() throws Exception {
        var f = create("{}", null, 2, Map.of());
        var e = f.evidence();
        assertThat(e.w()).isEqualTo("214a340c39f690fa3bdfac401a22ccafb5060d7a503a84ae9bf516a004afd1b2");
        assertThat(e.id().toString()).isEqualTo("214a340c-39f6-80fa-bbdf-ac401a22ccaf");
        assertThat(e.locator()).isEqualTo("qobj/v1/" + e.w() + ".bin");
        String golden = """
                {
                  "body_event_status":"MISSING","body_event_id":null,"broker_id_relation":"MISSING",
                  "stable_property_digest":"3de83c7165d81ddca058addbab1be2a79e79c15d3bdbcde8954005eb476b0464",
                  "consumer":"notification.order-events.v1",
                  "exchange":{"value":"ex","kind":"SAFE"},
                  "routing_key":{"kind":"SAFE","value":"route"},
                  "content_type":{"kind":"NULL","value":""},
                  "content_encoding":{"kind":"NULL","value":""},
                  "amqp_type":{"kind":"NULL","value":""},
                  "delivery_mode":{"kind":"INT","value":"2"},
                  "message_id":{"kind":"NULL","value":""},
                  "correlation_id":{"kind":"NULL","value":""},
                  "expiration":{"kind":"NULL","value":""},
                  "header.schemaVersion":{"kind":"ABSENT","value":""}
                }
                """;
        assertThat(f.stable()).isEqualTo(JSON.readTree(golden));
        try (var writer = appConnection(); var reader = appConnection(); var s = reader.createStatement()) {
            s.execute("CREATE TEMP TABLE notification_quarantine(dummy text)");
            s.execute("SET search_path=pg_temp,public");
            writer.setAutoCommit(false);
            Object[] args = f.arguments();
            args[6] = golden;
            assertThat(probe(reader, args)).isZero();
            f.insert(writer, e.locator(), f.metadata());
            assertThat(probe(reader, args)).isZero();
            assertThat(probe(writer, args)).isZero();
            writer.rollback();
            assertThat(probe(reader, args)).isZero();
            f.insert(writer, e.locator(), f.metadata());
            assertThat(probe(reader, args)).isZero();
            writer.commit();
            assertThat(probe(reader, args)).isOne();
            assertThat(JSON.readTree(migrator().sql("""
                    SELECT amqp_metadata::text FROM notification.notification_quarantine WHERE quarantine_id = ?
                    """).param(e.id()).query(String.class).single())).isEqualTo(f.metadata());
            String collision = e.w().substring(0, 32) + "0".repeat(32);
            Object[] wrong = {collision, "a".repeat(64), 3L, EVENT, 1, "other", "{}", UUID.randomUUID()};
            for (int i = 0; i < args.length; i++) {
                var changed = args.clone();
                changed[i] = wrong[i];
                assertThat(probe(reader, changed)).isZero();
                if (i != 3) {
                    changed[i] = null;
                    assertThat(probe(reader, changed)).isZero();
                }
            }
            for (String bad : List.of("null", "[]", "42", "true", "\"text\"")) {
                var changed = args.clone();
                changed[6] = bad;
                assertThat(probe(reader, changed)).isZero();
            }
            for (String bad : List.of("", e.w().toUpperCase(Locale.ROOT), "a".repeat(63), "g".repeat(64))) {
                var changed = args.clone();
                changed[0] = bad;
                assertThat(probe(reader, changed)).isZero();
            }
            assertThat(probe(reader, args)).isOne();
        }
    }

    @Test
    void probeRoundTripsWireCaseAndFilteredFields() throws Exception {
        String raw = "{\"eventId\":\"" + EVENT + "\"}";
        try (var app = appConnection()) {
            for (var f : List.of(create(raw, EVENT, Integer.MIN_VALUE, Map.of("schemaVersion", Long.MAX_VALUE)),
                    create(raw, EVENT.toLowerCase(Locale.ROOT), Integer.MAX_VALUE, Map.of("schemaVersion", Long.MIN_VALUE)),
                    create("{}", EVENT, null, Map.of("schemaVersion", "1")),
                    create("null", "", 1, Map.of("schemaVersion", "")),
                    create("{", "bad", 2, Map.of("schemaVersion", " ")),
                    create(raw, null, 0, Collections.singletonMap("schemaVersion", null)))) {
                f.insert(app, f.evidence().locator(), f.metadata());
                assertThat(probe(app, f.arguments())).isOne();
                if (f.evidence().body().eventId() != null) {
                    var changed = f.arguments();
                    changed[3] = EVENT.toLowerCase(Locale.ROOT);
                    assertThat(probe(app, changed)).isZero();
                    changed[3] = null;
                    assertThat(probe(app, changed)).isZero();
                }
            }
        }
    }

    @Test
    void probeRejectsNoncanonicalInputEvenWhenStoredIdentically() throws SQLException {
        // V001 allows arbitrary metadata objects. Equality alone would accept these rows.
        List<Consumer<ObjectNode>> corruptions = List.of(
                s -> s.remove("expiration"),
                s -> s.put("extra", true),
                s -> s.put("consumer", "another"),
                s -> s.put("body_event_id", ""),
                s -> s.put("body_event_status", "UNIQUE"),
                s -> s.put("body_event_status", "missing"),
                s -> s.put("broker_id_relation", "MATCH"),
                s -> s.put("stable_property_digest", "A".repeat(64)),
                s -> s.put("stable_property_digest", 0),
                s -> s.putNull("exchange"),
                s -> s.putArray("routing_key"),
                s -> s.withObject("/exchange").put("kind", "safe"),
                s -> s.withObject("/exchange").put("value", "a".repeat(129)),
                s -> s.withObject("/exchange").put("value", "bad value"),
                s -> s.withObject("/exchange").put("extra", ""),
                s -> s.withObject("/exchange").remove("value"),
                s -> s.withObject("/expiration").put("value", "x"),
                s -> s.withObject("/message_id").put("kind", "SAFE").put("value", "not-uuid"),
                s -> s.withObject("/correlation_id").put("kind", "REDACTED_SHA256").put("value", "abc"),
                s -> s.withObject("/delivery_mode").put("value", 2),
                s -> s.withObject("/delivery_mode").put("value", "02"),
                s -> s.withObject("/delivery_mode").put("value", "-0"),
                s -> s.withObject("/delivery_mode").put("value", "2147483648"),
                s -> s.withObject("/header.schemaVersion").put("kind", "INT").put("value", "9223372036854775808"),
                s -> s.withObject("/header.schemaVersion").put("kind", "INVALID").put("value", "INT:1"),
                s -> s.putObject("header").set("schemaVersion", s.remove("header.schemaVersion")));
        try (var app = appConnection()) {
            for (int i = 0; i < corruptions.size(); i++) {
                var f = create("{\"case\":" + i + "}", null, 2, Map.of());
                corruptions.get(i).accept(f.stable());
                f.insert(app, f.evidence().locator(), f.metadata());
                assertThat(probe(app, f.arguments())).as("invalid shape %d", i).isZero();
            }
        }
    }

    @Test
    void probeRejectsWrongStorageAndDistinctCanonicalTuples() throws SQLException {
        try (var app = appConnection()) {
            for (String scenario : List.of("inline", "legacy", "locator", "namespace", "extra", "format",
                    "identity", "key", "token", "digest", "empty", "status", "bad-key")) {
                var f = create("{\"case\":\"" + scenario + "\"}", null, 2, Map.of());
                ObjectNode metadata = f.metadata().deepCopy();
                ObjectNode outer = metadata.withObject("/" + NAMESPACE);
                String locator = f.evidence().locator();
                var args = f.arguments();
                switch (scenario) {
                    case "inline" -> locator = null;
                    case "legacy" -> metadata.removeAll();
                    case "locator" -> locator += ".other";
                    case "namespace" -> metadata.set("other", metadata.remove(NAMESPACE));
                    case "extra" -> outer.put("other", 1);
                    case "format" -> outer.put("format_version", "2");
                    case "identity" -> outer.put("write_identity", f.evidence().w().substring(0, 32) + "1".repeat(32));
                    case "key" -> outer.put("key_id", "other");
                    case "token" -> outer.put("write_attempt_id", UUID.randomUUID().toString());
                    case "digest" -> outer.withObject("/stable").put("stable_property_digest", "0".repeat(64));
                    case "empty" -> outer.withObject("/stable/expiration").put("kind", "EMPTY");
                    case "status" -> outer.withObject("/stable").put("body_event_status", "INVALID");
                    case "bad-key" -> {
                        args[5] = "bad.key";
                        outer.put("key_id", "bad.key");
                    }
                    default -> throw new AssertionError(scenario);
                }
                f.insert(app, locator, metadata);
                assertThat(probe(app, args)).as(scenario).isZero();
            }
        }
    }

    @Test
    void freshMigrationHasValidChecksumAndSeparateLeastPrivilegeRoles() throws SQLException {
        flyway.validate();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo(APP);
        assertThat(jdbc.sql("SELECT current_database()").query(String.class).single())
                .isEqualTo("notification_db");
        assertThat(migrator().sql("SELECT current_user").query(String.class).single()).isEqualTo(MIGRATOR);
        assertThat(migrator().sql("""
                SELECT checksum FROM notification.flyway_schema_history WHERE version = '001' AND success
                """).query(Integer.class).single()).isNotNull();
        assertThat(migrator().sql("""
                SELECT tableowner FROM pg_tables
                WHERE schemaname = 'notification' AND tablename = 'inbox_messages'
                """).query(String.class).single()).isEqualTo(MIGRATOR);

        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), APP, APP_PASSWORD);
             var statement = connection.createStatement()) {
            for (String sql : List.of("CREATE TABLE notification.forbidden (id int)",
                    "SELECT * FROM notification.flyway_schema_history",
                    "SELECT * FROM notification.notification_quarantine",
                    "DELETE FROM notification.inbox_messages")) {
                assertThatThrownBy(() -> statement.execute(sql))
                        .isInstanceOfSatisfying(SQLException.class,
                                error -> assertThat(error.getSQLState()).isEqualTo("42501"));
            }
        }
    }

    @Test
    void classifiesAllSixCanonicalCasesWithoutOverwritingOriginalHashes() throws IOException {
        JsonNode manifest = fixture("manifest.json");
        for (JsonNode item : manifest.path("cases")) {
            JsonNode body = fixture(item.path("body").asText());
            InboxRepository.Entry entry = entry(manifest.path("consumerName").asText(), body,
                    item.path("envelopeDedupeHash").asText(), FIXTURE_RETAIN_UNTIL);
            String expected = item.path("expected").asText();
            assertThat(persist(entry).name()).isEqualTo(expected.startsWith("CONFLICT") ? "CONFLICT" : expected);
        }
        assertThat(jdbc.sql("""
                SELECT count(*) FROM notification.inbox_messages WHERE consumer_name = 'notification.order-events.v1'
                """).query(Long.class).single()).isEqualTo(3);
        for (JsonNode item : manifest.path("cases")) {
            if (!item.path("expected").asText().equals("NEW")) {
                continue;
            }
            JsonNode body = fixture(item.path("body").asText());
            var hashes = jdbc.sql("""
                    SELECT payload_hash, envelope_dedupe_hash FROM notification.inbox_messages
                    WHERE consumer_name = 'notification.order-events.v1' AND event_id = :eventId
                    """).param("eventId", body.path("eventId").asText())
                    .query((row, index) -> List.of(row.getString(1), row.getString(2))).single();
            assertThat(hashes).containsExactly(body.path("payloadHash").asText(),
                    item.path("envelopeDedupeHash").asText());
        }
    }

    @Test
    void refusesMissingRetentionDeadlineAndRequiresTransaction() throws IOException {
        var entry = fixtureEntry("retention-test", null);
        assertThatThrownBy(() -> inbox.insertOrClassify(entry)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> persist(entry)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(inboxCount(entry)).isZero();
    }

    @Test
    void callerRollbackDoesNotLeaveAnInboxEntry() throws IOException {
        var entry = fixtureEntry("rollback-test", FIXTURE_RETAIN_UNTIL);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(inbox.insertOrClassify(entry)).isEqualTo(InboxRepository.Result.NEW);
            status.setRollbackOnly();
        });
        assertThat(inboxCount(entry)).isZero();
    }

    @Test
    void concurrentInsertAllowsOnlyOneInboxEntry() throws Exception {
        var entry = fixtureEntry("concurrent-test", FIXTURE_RETAIN_UNTIL);
        var other = fixtureEntry("concurrent-test", FIXTURE_RETAIN_UNTIL);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return persist(entry);
            });
            var second = executor.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return persist(other);
            });
            start.countDown();
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(InboxRepository.Result.NEW, InboxRepository.Result.DUPLICATE);
            assertThat(inboxCount(entry)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void preservesEncryptedRawBytesAndDurableReferenceWithAudit() throws Exception {
        byte[] raw = new byte[] {0, (byte) 0xff, 10, 13};
        var key = KeyGenerator.getInstance("AES").generateKey();
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(raw);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        UUID inlineId = UUID.randomUUID();
        quarantine.insert(quarantineEntry(inlineId, null, encrypted, digest, raw.length, FIXTURE_RETAIN_UNTIL));

        byte[] stored = migrator().sql("""
                SELECT encrypted_raw_body FROM notification.notification_quarantine
                WHERE quarantine_id = :id
                """).param("id", inlineId).query(byte[].class).single();
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        assertThat(cipher.doFinal(stored)).isEqualTo(raw);

        UUID refId = UUID.randomUUID();
        quarantine.insert(quarantineEntry(refId, "fixture-object-ref", null, digest, raw.length,
                FIXTURE_RETAIN_UNTIL));
        assertThat(migrator().sql("""
                SELECT raw_body_ref, fingerprint, byte_size, amqp_metadata->>'content_type',
                       observed_at, recorded_at, retain_until
                FROM notification.notification_quarantine WHERE quarantine_id = :id
                """).param("id", refId).query((rs, index) -> List.of(rs.getString(1), rs.getString(2),
                        rs.getLong(3), rs.getString(4), rs.getObject(5, OffsetDateTime.class),
                        rs.getObject(6, OffsetDateTime.class), rs.getObject(7, OffsetDateTime.class))).single())
                .containsExactly("fixture-object-ref", digest, 4L, "application/json",
                        RECEIVED, RECEIVED, FIXTURE_RETAIN_UNTIL);
    }

    @Test
    void quarantineRequiresOneStorageFormAndExplicitRetention() {
        String digest = "a".repeat(64);
        for (var entry : List.of(
                quarantineEntry(UUID.randomUUID(), null, null, digest, 1, FIXTURE_RETAIN_UNTIL),
                quarantineEntry(UUID.randomUUID(), "ref", new byte[] {1}, digest, 1, FIXTURE_RETAIN_UNTIL),
                quarantineEntry(UUID.randomUUID(), "ref", null, digest, 1, null))) {
            assertThatThrownBy(() -> quarantine.insert(entry)).isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void freshTaskMigrationHasIndexesAndScopedGrants() {
        var admin = migrator();
        assertThat(admin.sql("""
                SELECT indexname FROM pg_indexes WHERE schemaname = 'notification'
                AND tablename = 'notification_tasks'
                """).query(String.class).list()).contains("notification_tasks_due_idx", "notification_tasks_lease_idx");
        assertThat(jdbc.sql("SELECT count(*) FROM notification.notification_attempts").query(Long.class).single())
                .isNotNegative();
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), APP, APP_PASSWORD);
             var statement = connection.createStatement()) {
            for (String sql : List.of("UPDATE notification.notification_tasks SET notification_id = notification_id",
                    "DELETE FROM notification.notification_tasks",
                    "INSERT INTO notification.notification_attempts (outcome) VALUES ('SENT')")) {
                assertThatThrownBy(() -> statement.execute(sql))
                        .isInstanceOfSatisfying(SQLException.class,
                                error -> assertThat(error.getSQLState()).isEqualTo("42501"));
            }
        } catch (SQLException error) {
            throw new IllegalStateException(error);
        }
    }

    @Test
    void upgradesFromV001PreservingInboxQuarantineAndChecksum() throws SQLException {
        String name = "notification_upgrade";
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + name);
            statement.execute("REVOKE CONNECT ON DATABASE " + name + " FROM PUBLIC");
            statement.execute("GRANT CONNECT, CREATE ON DATABASE " + name + " TO " + MIGRATOR);
        }
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort() + "/" + name;
        var configuration = Flyway.configure().dataSource(url, MIGRATOR, MIGRATOR_PASSWORD)
                .defaultSchema("notification").cleanDisabled(true);
        assertThat(configuration.target("001").load().migrate().migrationsExecuted).isEqualTo(1);
        JdbcClient upgrade = JdbcClient.create(new DriverManagerDataSource(url, MIGRATOR, MIGRATOR_PASSWORD));
        String checksumSql = "SELECT checksum FROM notification.flyway_schema_history WHERE version = '001'";
        int checksum = upgrade.sql(checksumSql).query(Integer.class).single();
        UUID inboxId = UUID.randomUUID();
        UUID quarantineId = UUID.randomUUID();
        upgrade.sql("""
                INSERT INTO notification.inbox_messages VALUES (
                    :id, 'upgrade', 'upgrade-event', 'OrderConfirmed', 1, repeat('a',64),
                    repeat('b',64), NULL, now(), now(), :retainUntil, 'ACCEPTED')
                """).param("id", inboxId).param("retainUntil", FIXTURE_RETAIN_UNTIL).update();
        upgrade.sql("""
                INSERT INTO notification.notification_quarantine (
                    quarantine_id, reason, raw_body_ref, fingerprint, byte_size, amqp_metadata,
                    observed_at, recorded_at, retain_until
                ) VALUES (:id, 'UPGRADE_FIXTURE', 'original-ref', repeat('a',64), 5, '{}', now(), now(), :retainUntil)
                """).param("id", quarantineId).param("retainUntil", FIXTURE_RETAIN_UNTIL).update();
        String inboxSql = "SELECT to_jsonb(i)::text FROM notification.inbox_messages i WHERE inbox_id = :id";
        String quarantineSql = """
                SELECT to_jsonb(q)::text FROM notification.notification_quarantine q WHERE quarantine_id = :id
                """;
        String inboxBefore = upgrade.sql(inboxSql).param("id", inboxId).query(String.class).single();
        String quarantineBefore = upgrade.sql(quarantineSql).param("id", quarantineId).query(String.class).single();

        Flyway latest = configuration.target("latest").load();
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(4);
        latest.validate();
        assertThat(latest.migrate().migrationsExecuted).isZero();
        assertThat(upgrade.sql(checksumSql).query(Integer.class).single()).isEqualTo(checksum);
        assertThat(upgrade.sql(inboxSql).param("id", inboxId).query(String.class).single()).isEqualTo(inboxBefore);
        assertThat(upgrade.sql(quarantineSql).param("id", quarantineId).query(String.class).single())
                .isEqualTo(quarantineBefore);
        assertThat(upgrade.sql("""
                INSERT INTO notification.notification_tasks (
                    task_id, inbox_id, notification_id, notification_type, channel,
                    payload_snapshot, status, attempt_count, next_attempt_at
                ) VALUES (:id, :inbox, 'notification:upgrade-event:upgrade:internal', 'upgrade',
                          'internal', '{}', 'PENDING', 0, now())
                """).param("id", UUID.randomUUID()).param("inbox", inboxId).update()).isEqualTo(1);
    }

    @Test
    void commitsZeroOneAndManyTasksWithStableIdentity() throws IOException {
        JsonNode manifest = fixture("manifest.json");
        for (int count = 0; count < 3; count++) {
            JsonNode item = manifest.path("cases").get(count);
            JsonNode body = fixture(item.path("body").asText());
            var entry = entry("cardinality", body, item.path("envelopeDedupeHash").asText(), FIXTURE_RETAIN_UNTIL);
            List<TaskRepository.PlannedTask> plan = switch (count) {
                case 0 -> List.of();
                case 1 -> List.of(planned("cardinality", "internal"));
                default -> List.of(planned("cardinality", "internal"), planned("cardinality", "mock"));
            };
            assertThat(intake.persist(entry, plan)).isEqualTo(InboxRepository.Result.NEW);
            assertThat(taskCount(entry.inboxId())).isEqualTo(count);
            if (count > 0) {
                var task = tasks.findByNotificationId("notification:" + entry.eventId() + ":cardinality:internal")
                        .orElseThrow();
                assertThat(task.inboxId()).isEqualTo(entry.inboxId());
                assertThat(task.eventId()).isEqualTo(entry.eventId());
                assertThat(task.status()).isEqualTo("PENDING");
                assertThat(task.nextAttemptAt()).isEqualTo(RECEIVED);
                assertThat(JSON.readTree(task.payloadSnapshot()).path("fixture").asBoolean()).isTrue();
            }
        }
        assertThat(jdbc.sql("SELECT count(*) FROM notification.inbox_messages WHERE consumer_name = 'cardinality'")
                .query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void secondTaskFailureRollsBackTheInboxAndFirstTask() throws IOException {
        var entry = fixtureEntry("task-rollback", FIXTURE_RETAIN_UNTIL);
        var first = planned("rollback", "internal");
        var invalid = new TaskRepository.PlannedTask("rollback", "mock", "{}", null);
        assertThatThrownBy(() -> intake.persist(entry, List.of(first, invalid)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(inboxCount(entry)).isZero();
        assertThat(taskCount(entry.inboxId())).isZero();
        assertThat(intake.persist(entry, List.of(first))).isEqualTo(InboxRepository.Result.NEW);
    }

    @Test
    void duplicateAndBothCanonicalConflictsKeepOriginalTasksAndInbox() throws IOException {
        JsonNode manifest = fixture("manifest.json");
        var cases = manifest.path("cases");
        for (int index : List.of(0, 1, 3, 4, 5)) {
            var item = cases.get(index);
            var body = fixture(item.path("body").asText());
            var candidate = entry("atomic-fixtures", body, item.path("envelopeDedupeHash").asText(),
                    FIXTURE_RETAIN_UNTIL);
            var result = intake.persist(candidate, List.of(planned(index < 2 ? "original" : "unwanted", "internal")));
            assertThat(result).isEqualTo(index < 2 ? InboxRepository.Result.NEW : index == 3
                    ? InboxRepository.Result.DUPLICATE : InboxRepository.Result.CONFLICT);
            var original = tasks.findByNotificationId("notification:" + candidate.eventId() + ":original:internal")
                    .orElseThrow();
            assertThat(taskCount(original.inboxId())).isEqualTo(1);
            assertThat(tasks.findByNotificationId("notification:" + candidate.eventId() + ":unwanted:internal"))
                    .isEmpty();
            int originalIndex = body.path("eventType").asText().equals("OrderConfirmed") ? 0 : 1;
            var originalCase = cases.get(originalIndex);
            var originalBody = fixture(originalCase.path("body").asText());
            assertThat(jdbc.sql("""
                    SELECT payload_hash, envelope_dedupe_hash FROM notification.inbox_messages WHERE inbox_id = :id
                    """).param("id", original.inboxId()).query((rs, row) -> List.of(rs.getString(1), rs.getString(2)))
                    .single()).containsExactly(originalBody.path("payloadHash").asText(),
                            originalCase.path("envelopeDedupeHash").asText());
        }
    }

    @Test
    void concurrentIntakeCommitsOneCompleteTaskSet() throws Exception {
        var first = fixtureEntry("atomic-race", FIXTURE_RETAIN_UNTIL);
        var second = fixtureEntry("atomic-race", FIXTURE_RETAIN_UNTIL);
        var start = new CountDownLatch(1);
        var plan = List.of(planned("race", "internal"), planned("race", "mock"));
        var executor = Executors.newFixedThreadPool(2);
        try {
            var one = executor.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return intake.persist(first, plan);
            });
            var two = executor.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return intake.persist(second, plan);
            });
            start.countDown();
            assertThat(List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(InboxRepository.Result.NEW, InboxRepository.Result.DUPLICATE);
            assertThat(inboxCount(first)).isEqualTo(1);
            UUID winner = tasks.findByNotificationId("notification:" + first.eventId() + ":race:internal")
                    .orElseThrow().inboxId();
            assertThat(taskCount(winner)).isEqualTo(2);
            assertThat(taskCount(winner.equals(first.inboxId()) ? second.inboxId() : first.inboxId())).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void enforcesTaskAndAttemptIdentityForeignKeysAndLifecycle() throws IOException {
        var entry = fixtureEntry("task-constraints", FIXTURE_RETAIN_UNTIL);
        var task = planned("contract", "internal");
        assertThat(intake.persist(entry, List.of(task))).isEqualTo(InboxRepository.Result.NEW);
        assertThatThrownBy(() -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> tasks.insert(entry.inboxId(), task)))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        var anotherInbox = fixtureEntry("task-cross-inbox", FIXTURE_RETAIN_UNTIL);
        assertThatThrownBy(() -> intake.persist(anotherInbox, List.of(task)))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(inboxCount(anotherInbox)).isZero();
        UUID id = tasks.findByNotificationId("notification:" + entry.eventId() + ":contract:internal")
                .orElseThrow().taskId();

        String attemptSql = """
                INSERT INTO notification.notification_attempts (task_id, sequence_no, started_at)
                VALUES (:id, 1, now())
                """;
        var admin = migrator();
        assertThat(admin.sql(attemptSql).param("id", id).update()).isEqualTo(1);
        assertThatThrownBy(() -> admin.sql(attemptSql).param("id", id).update())
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThatThrownBy(() -> admin.sql(attemptSql).param("id", UUID.randomUUID()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        for (String sql : List.of(
                "UPDATE notification.notification_tasks SET status = 'INVALID' WHERE task_id = :id",
                "UPDATE notification.notification_tasks SET status = 'SENDING' WHERE task_id = :id",
                "UPDATE notification.notification_attempts SET outcome = 'UNKNOWN' WHERE task_id = :id",
                "DELETE FROM notification.notification_tasks WHERE task_id = :id")) {
            assertThatThrownBy(() -> admin.sql(sql).param("id", id).update())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    private static TaskRepository.PlannedTask planned(String type, String channel) {
        return new TaskRepository.PlannedTask(type, channel, "{\"fixture\":true}", RECEIVED);
    }

    private long taskCount(UUID inboxId) {
        return jdbc.sql("SELECT count(*) FROM notification.notification_tasks WHERE inbox_id = :id")
                .param("id", inboxId).query(Long.class).single();
    }

    private JdbcClient migrator() {
        return JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), MIGRATOR, MIGRATOR_PASSWORD));
    }

    private InboxRepository.Result persist(InboxRepository.Entry entry) {
        return new TransactionTemplate(transactions).execute(status -> inbox.insertOrClassify(entry));
    }

    private long inboxCount(InboxRepository.Entry entry) {
        return jdbc.sql("SELECT count(*) FROM notification.inbox_messages WHERE consumer_name = :name")
                .param("name", entry.consumerName()).query(Long.class).single();
    }

    private static InboxRepository.Entry fixtureEntry(String consumerName, OffsetDateTime retainUntil)
            throws IOException {
        return entry(consumerName, fixture("order-confirmed.json"),
                fixture("manifest.json").path("cases").get(0).path("envelopeDedupeHash").asText(), retainUntil);
    }

    private static InboxRepository.Entry entry(String consumerName, JsonNode body, String envelopeHash,
                                               OffsetDateTime retainUntil) {
        return new InboxRepository.Entry(UUID.randomUUID(), consumerName, body.path("eventId").asText(),
                body.path("eventType").asText(), body.path("schemaVersion").asInt(),
                body.path("payloadHash").asText(), envelopeHash, null, RECEIVED, RECEIVED, retainUntil,
                InboxRepository.Disposition.ACCEPTED);
    }

    private static QuarantineRepository.Entry quarantineEntry(UUID id, String ref, byte[] encrypted, String hash,
                                                               long size, OffsetDateTime retainUntil) {
        return new QuarantineRepository.Entry(id, null, null, null, "INVALID_SCHEMA", ref, encrypted, hash, size,
                "{\"content_type\":\"application/json\"}", RECEIVED, RECEIVED, retainUntil);
    }

    private static JsonNode fixture(String file) throws IOException {
        return JSON.readTree(new ClassPathResource("canonical-events/" + file).getContentAsString(StandardCharsets.UTF_8));
    }
}
