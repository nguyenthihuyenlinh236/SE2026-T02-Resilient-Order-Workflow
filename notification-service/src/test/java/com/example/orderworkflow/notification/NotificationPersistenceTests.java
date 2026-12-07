package com.example.orderworkflow.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    @Autowired PlatformTransactionManager transactions;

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
