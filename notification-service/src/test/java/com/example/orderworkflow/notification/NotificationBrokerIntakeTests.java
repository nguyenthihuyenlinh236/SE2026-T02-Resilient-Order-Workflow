package com.example.orderworkflow.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class NotificationBrokerIntakeTests {
    private static final String QUEUE = "row.notification.order-events.v1";
    private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
    private static final String PUBLISHER_PASSWORD = UUID.randomUUID().toString();
    private static final String CONSUMER_PASSWORD = UUID.randomUUID().toString();
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    private static final String MIGRATION_PASSWORD = UUID.randomUUID().toString();
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("notification_db").withPassword(UUID.randomUUID().toString());

    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>(
            "rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173")
            .withNetwork(NETWORK).withNetworkAliases("rabbitmq").withExposedPorts(5672, 15672)
            .withEnv("RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS", "-rabbit collect_statistics_interval 1000")
            .withEnv("RABBITMQ_DEFAULT_USER", "test-admin").withEnv("RABBITMQ_DEFAULT_PASS", ADMIN_PASSWORD)
            .waitingFor(Wait.forHttp("/api/overview").forPort(15672).withBasicCredentials("test-admin", ADMIN_PASSWORD));

    @Container
    static final GenericContainer<?> TOPOLOGY = new GenericContainer<>(
            "python:3.13-alpine@sha256:2d9aefe2fef018a7eb2c13064c89c71929800fd2e5dccdbf52ea5da5bb8d929a")
            .dependsOn(RABBIT).withNetwork(NETWORK)
            .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/topology.py"), "/app/topology.py")
            .withEnv("RABBITMQ_ADMIN_USERNAME", "test-admin").withEnv("RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD)
            .withEnv("RABBITMQ_PUBLISHER_PASSWORD", PUBLISHER_PASSWORD)
            .withEnv("RABBITMQ_CONSUMER_PASSWORD", CONSUMER_PASSWORD)
            .withEnv("RABBITMQ_QUEUE_MAX_LENGTH_BYTES", "16384")
            .withCommand("sh", "-ec", "python /app/topology.py provision && python /app/topology.py check && sleep infinity")
            .waitingFor(Wait.forLogMessage(".*RabbitMQ topology and service permissions are ready.*\\n", 1));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE notification_app LOGIN PASSWORD '" + APP_PASSWORD + "'");
            sql.execute("CREATE ROLE notification_migrator LOGIN PASSWORD '" + MIGRATION_PASSWORD + "'");
            sql.execute("REVOKE CONNECT ON DATABASE notification_db FROM PUBLIC");
            sql.execute("GRANT CONNECT ON DATABASE notification_db TO notification_app");
            sql.execute("GRANT CONNECT, CREATE ON DATABASE notification_db TO notification_migrator");
        }
        registry.add("POSTGRES_HOST", POSTGRES::getHost);
        registry.add("POSTGRES_PORT", POSTGRES::getFirstMappedPort);
        registry.add("NOTIFICATION_DB_USER", () -> "notification_app");
        registry.add("NOTIFICATION_DB_PASSWORD", () -> APP_PASSWORD);
        registry.add("NOTIFICATION_MIGRATION_USER", () -> "notification_migrator");
        registry.add("NOTIFICATION_MIGRATION_PASSWORD", () -> MIGRATION_PASSWORD);
    }

    @MockitoSpyBean NotificationDeliveryHandler handler;
    @Autowired JdbcClient jdbc;
    @MockitoSpyBean NotificationQuarantineService quarantine;

    private static final byte[] KEY = new SecureRandom().generateSeed(32);

    @TestConfiguration(proxyBeanMethods = false)
    static class RecoveryConfiguration {
        @Bean
        NotificationQuarantineService quarantine(QuarantineRepository repository) {
            return new NotificationQuarantineService(repository, new QuarantineCipher("test-v1", KEY));
        }
    }

    @BeforeEach
    void resetIsolatedQueue() throws Exception {
        try (var admin = connect("test-admin", ADMIN_PASSWORD); var monitor = admin.createChannel()) {
            await(() -> monitor.queueDeclarePassive(QUEUE).getConsumerCount() == 0);
            monitor.queuePurge(QUEUE);
        }
    }

    @Test
    void realBrokerAcceptsThreeTerminalsAndDedupeButKeepsConflictUnacked() throws Exception {
        try (Connection publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             Connection consumer = connect(NotificationDeliveryHandler.CONSUMER_NAME, CONSUMER_PASSWORD);
             Channel output = publisher.createChannel()) {
            output.confirmSelect();
            long initialInbox = count("inbox_messages");
            long initialTasks = count("notification_tasks");
            try (Channel input = consumer.createChannel()) {
                for (String name : List.of("order-confirmed.json", "order-failed.json", "order-expired.json")) {
                    publish(output, NotificationEventValidatorTests.fixture(name));
                    assertThat(handle(input, receive(input)).outcome()).isEqualTo(NotificationDeliveryHandler.Outcome.ACK_NEW);
                }
                publish(output, NotificationEventValidatorTests.fixture("order-confirmed.json"));
                assertThat(handle(input, receive(input)).outcome()).isEqualTo(NotificationDeliveryHandler.Outcome.ACK_DUPLICATE);
                assertThat(count("inbox_messages")).isEqualTo(initialInbox + 3);
                assertThat(count("notification_tasks")).isEqualTo(initialTasks + 3);

                publish(output, NotificationEventValidatorTests.fixture("order-confirmed-envelope-conflict.json"));
                assertThat(handle(input, receive(input)).outcome())
                        .isEqualTo(NotificationDeliveryHandler.Outcome.QUARANTINE_REQUIRED);
            }
            // Closing the test channel forces broker redelivery of the unacked conflict.
            try (Channel next = consumer.createChannel()) {
                Delivery redelivered = receive(next);
                assertThat(redelivered.getEnvelope().isRedeliver()).isTrue();
                next.basicAck(redelivered.getEnvelope().getDeliveryTag(), false);
                assertThat(next.basicGet(QUEUE, false)).isNull();
            }
        }
    }

    @Test
    void realConsumerQuarantinesInvalidBytesAndRestoresWithFreshCipher() throws Exception {
        byte[] raw = {(byte) 0xc3, 0x20, 0x00};
        String id = UUID.randomUUID().toString();
        var worker = worker(2048);
        try (var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel()) {
            output.confirmSelect();
            worker.start();
            publishRaw(output, id, raw);
            try (var database = adminDatabase(); var statement = database.prepareStatement("""
                    SELECT encrypted_raw_body, fingerprint, byte_size, reason, amqp_metadata::text
                    FROM notification.notification_quarantine WHERE event_id = ?
                    """)) {
                statement.setString(1, id);
                boolean restored = false;
                for (int attempt = 0; attempt < 100; attempt++) {
                    try (var result = statement.executeQuery()) {
                        if (result.next()) {
                            var cipher = new QuarantineCipher("test-v1", KEY);
                            byte[] sealed = result.getBytes(1);
                            assertThat(sealed).isNotEqualTo(raw);
                            assertThat(cipher.restore(sealed, result.getString(2), result.getLong(3))).isEqualTo(raw);
                            assertThat(result.getString(4)).isNotBlank();
                            assertThat(result.getString(5)).contains(id, "row.events.v1");
                            assertThat(result.next()).isFalse();
                            restored = true;
                            break;
                        }
                    }
                    Thread.sleep(100);
                }
                assertThat(restored).isTrue();
            }
            assertThatThrownBy(() -> jdbc.sql(
                    "SELECT count(*) FROM notification.notification_quarantine").query(Long.class).single())
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            worker.stop();
        }
    }

    @Test
    void oversizedDeliveryIsStillAvailableAfterConsumerStops() throws Exception {
        byte[] raw = new byte[256];
        String id = UUID.randomUUID().toString();
        var worker = worker(128);
        try (var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel();
             var admin = connect("test-admin", ADMIN_PASSWORD);
             var monitor = admin.createChannel()) {
            output.confirmSelect();
            publishRaw(output, id, raw);
            worker.start();
            boolean held = false;
            for (int attempt = 0; attempt < 100; attempt++) {
                var state = monitor.queueDeclarePassive(QUEUE);
                if (state.getConsumerCount() == 1 && state.getMessageCount() == 0) {
                    held = true;
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(held).isTrue();
            worker.stop();
            var received = receive(monitor);
            assertThat(received.getEnvelope().isRedeliver()).isTrue();
            assertThat(received.getProperties().getMessageId()).isEqualTo(id);
            assertThat(received.getBody()).isEqualTo(raw);
            monitor.basicAck(received.getEnvelope().getDeliveryTag(), false);
        } finally {
            worker.stop();
        }
    }

    @Test
    void brokerRedeliversAfterWriteFailureAndAfterCommitWithLostAck() throws Exception {
        var event = (ObjectNode) NotificationEventValidatorTests.fixture("order-confirmed.json");
        String id = UUID.randomUUID().toString();
        event.put("eventId", id);
        try (var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel();
             var consumer = connect(NotificationDeliveryHandler.CONSUMER_NAME, CONSUMER_PASSWORD)) {
            output.confirmSelect();
            publish(output, event);
            try (var input = consumer.createChannel()) {
                Delivery delivery = receive(input);
                OffsetDateTime now = OffsetDateTime.now();
                assertThatThrownBy(() -> handler.handle(input, delivery, now, now.plusMinutes(10),
                        validated -> List.of(new TaskRepository.PlannedTask(validated.eventType(), "internal", "{", now))))
                        .isInstanceOf(org.springframework.dao.DataAccessException.class);
                assertThat(inboxFor(id)).isZero();
            }
            long initialTasks = count("notification_tasks");
            try (var input = consumer.createChannel()) {
                Delivery delivery = receive(input);
                assertThat(delivery.getEnvelope().isRedeliver()).isTrue();
                Channel lostAck = mock(Channel.class);
                doThrow(new IOException("Injected ACK loss")).when(lostAck)
                        .basicAck(delivery.getEnvelope().getDeliveryTag(), false);
                assertThatThrownBy(() -> handle(lostAck, delivery)).isInstanceOf(IOException.class);
                assertThat(inboxFor(id)).isEqualTo(1);
                assertThat(count("notification_tasks")).isEqualTo(initialTasks + 1);
            }
            try (var input = consumer.createChannel()) {
                Delivery delivery = receive(input);
                assertThat(delivery.getEnvelope().isRedeliver()).isTrue();
                assertThat(handle(input, delivery).outcome()).isEqualTo(NotificationDeliveryHandler.Outcome.ACK_DUPLICATE);
                assertThat(inboxFor(id)).isEqualTo(1);
                assertThat(count("notification_tasks")).isEqualTo(initialTasks + 1);
            }
        }
    }

    @Test
    void consumerBacksOffOnInboxAndQuarantineWriteFailuresThenRecovers() throws Exception {
        var event = (ObjectNode) NotificationEventValidatorTests.fixture("order-failed.json");
        String inboxId = UUID.randomUUID().toString();
        String quarantineId = UUID.randomUUID().toString();
        event.put("eventId", inboxId);
        try (var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel();
             var admin = connect("test-admin", ADMIN_PASSWORD);
             var monitor = admin.createChannel();
             var database = adminDatabase();
             var sql = database.createStatement()) {
            output.confirmSelect();
            sql.execute("REVOKE INSERT ON notification.inbox_messages FROM notification_app");
            var inboxWorker = worker(2048);
            try {
                publish(output, event);
                inboxWorker.start();
                verify(handler, timeout(5000).atLeastOnce()).handle(any(),
                        argThat(delivery -> delivery != null && inboxId.equals(delivery.getProperties().getMessageId())),
                        any(), any(), any());
                awaitBlocked(monitor);
                assertThat(inboxFor(inboxId)).isZero();
                sql.execute("GRANT INSERT ON notification.inbox_messages TO notification_app");
                await(() -> inboxFor(inboxId) == 1);
            } finally {
                inboxWorker.stop();
                sql.execute("GRANT INSERT ON notification.inbox_messages TO notification_app");
            }
            sql.execute("REVOKE INSERT ON notification.notification_quarantine FROM notification_app");
            var quarantineWorker = worker(2048);
            try {
                publishRaw(output, quarantineId, new byte[] {(byte) 0xff});
                quarantineWorker.start();
                verify(quarantine, timeout(5000).atLeastOnce()).persist(
                        argThat(delivery -> delivery != null && quarantineId.equals(delivery.getProperties().getMessageId())), any(), any(), any());
                awaitBlocked(monitor);
                assertThat(quarantineCount(database, quarantineId)).isZero();
                sql.execute("GRANT INSERT ON notification.notification_quarantine TO notification_app");
                await(() -> quarantineCount(database, quarantineId) == 1);
            } finally {
                quarantineWorker.stop();
                sql.execute("GRANT INSERT ON notification.notification_quarantine TO notification_app");
            }
        }
    }

    @Test
    void competingBrokerChannelsCommitOneInboxAndOneTask() throws Exception {
        var event = (ObjectNode) NotificationEventValidatorTests.fixture("order-expired.json");
        String id = UUID.randomUUID().toString();
        event.put("eventId", id);
        var threads = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel();
             var first = connect(NotificationDeliveryHandler.CONSUMER_NAME, CONSUMER_PASSWORD);
             var second = connect(NotificationDeliveryHandler.CONSUMER_NAME, CONSUMER_PASSWORD);
             var firstChannel = first.createChannel();
             var secondChannel = second.createChannel()) {
            output.confirmSelect();
            publish(output, event);
            publish(output, event);
            long initialTasks = count("notification_tasks");
            var gate = new java.util.concurrent.CyclicBarrier(2);
            var results = threads.invokeAll(List.of(firstChannel, secondChannel).stream().map(channel ->
                    (java.util.concurrent.Callable<NotificationDeliveryHandler.Outcome>) () -> {
                        var delivery = receive(channel);
                        gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                        return handle(channel, delivery).outcome();
                    }).toList(), 15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(
                    NotificationDeliveryHandler.Outcome.ACK_NEW, NotificationDeliveryHandler.Outcome.ACK_DUPLICATE);
            assertThat(inboxFor(id)).isEqualTo(1);
            assertThat(count("notification_tasks")).isEqualTo(initialTasks + 1);
        } finally {
            threads.shutdownNow();
        }
    }

    private static long quarantineCount(java.sql.Connection database, String id) throws SQLException {
        try (var statement = database.prepareStatement(
                "SELECT count(*) FROM notification.notification_quarantine WHERE event_id = ?")) {
            statement.setString(1, id);
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static void awaitBlocked(Channel monitor) throws Exception {
        await(() -> {
            var state = monitor.queueDeclarePassive(QUEUE);
            return state.getConsumerCount() == 0 && state.getMessageCount() == 1;
        });
    }

    @FunctionalInterface
    private interface Check {
        boolean passes() throws Exception;
    }

    private static void await(Check check) throws Exception {
        for (int attempt = 0; attempt < 150; attempt++) {
            if (check.passes()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for recovery condition");
    }

    @Test
    void springRuntimeQuarantinesBothConflictsBeforeAck(@TempDir Path directory) throws Exception {
        var original = (ObjectNode) NotificationEventValidatorTests.fixture("order-confirmed.json");
        String id = UUID.randomUUID().toString();
        original.put("eventId", id);
        var payloadConflict = original.deepCopy();
        ((ObjectNode) payloadConflict.path("payload")).put("testOptional", "payload-conflict");
        payloadConflict.put("payloadHash", CanonicalNotificationJson.hash(payloadConflict.path("payload")));
        var envelopeConflict = original.deepCopy().put("commandId", "changed-command");
        long tasksBefore = count("notification_tasks");

        try (var app = startApp("test", runtimeProperties(directory));
             var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel();
             var database = adminDatabase();
             var locker = adminDatabase();
             var lock = locker.createStatement()) {
            assertThat(app.getBeansOfType(NotificationConsumer.class)).hasSize(1);
            output.confirmSelect();
            long originalAckCount = ackCount();
            publish(output, original);
            await(() -> inboxFor(id) == 1 && ackCount() > originalAckCount);
            var inboxBefore = snapshot(database, "inbox_messages", id);
            var tasksSnapshot = snapshot(database, "notification_tasks", id);
            assertThat(tasksSnapshot).hasSize(1);

            for (var candidate : List.of(payloadConflict, envelopeConflict)) {
                long before = quarantineCount(database, id);
                long acksBefore = ackCount();
                locker.setAutoCommit(false);
                lock.execute("LOCK TABLE notification.notification_quarantine IN ACCESS EXCLUSIVE MODE");
                try {
                    publish(output, candidate);
                    await(() -> waitingForQuarantineLock(database));
                    await(() -> queueStats().path("messages_unacknowledged").asInt() == 1);
                    assertThat(ackCount()).isEqualTo(acksBefore);
                } finally {
                    locker.commit();
                }
                await(() -> quarantineCount(database, id) == before + 1);
                await(() -> ackCount() >= acksBefore + 1
                        && queueStats().path("messages_unacknowledged").asInt(-1) == 0);
            }
            assertThat(snapshot(database, "inbox_messages", id)).isEqualTo(inboxBefore);
            assertThat(snapshot(database, "notification_tasks", id)).isEqualTo(tasksSnapshot);
            assertThat(count("notification_tasks")).isEqualTo(tasksBefore + 1);
            verifyConflictEvidence(database, original, payloadConflict);
            verifyConflictEvidence(database, original, envelopeConflict);
        }
    }

    @Test
    void springRuntimeRecoversAfterDatabaseConnectionsAreTerminated(@TempDir Path directory, CapturedOutput logs)
            throws Exception {
        var first = (ObjectNode) NotificationEventValidatorTests.fixture("order-failed.json");
        var second = (ObjectNode) NotificationEventValidatorTests.fixture("order-expired.json");
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        first.put("eventId", firstId);
        second.put("eventId", secondId);
        try (var app = startApp("demo", runtimeProperties(directory));
             var publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             var output = publisher.createChannel();
             var database = adminDatabase();
             var sql = database.createStatement();
             var admin = connect("test-admin", ADMIN_PASSWORD);
             var monitor = admin.createChannel()) {
            output.confirmSelect();
            await(() -> consumerPrefetch() == 1);
            long acksBefore = ackCount();
            sql.execute("ALTER ROLE notification_app NOLOGIN");
            try {
                sql.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'notification_app'");
                assertThatThrownBy(() -> DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                        "notification_app", APP_PASSWORD)).isInstanceOf(SQLException.class);
                publish(output, first);
                publish(output, second);
                await(() -> logs.getOut().contains("Notification intake paused; retry in 1 seconds")
                        && logs.getOut().contains("Notification intake paused; retry in 2 seconds"));
                await(() -> {
                    var state = monitor.queueDeclarePassive(QUEUE);
                    return state.getMessageCount() == 2 && state.getConsumerCount() == 0;
                });
                assertThat(ackCount()).isEqualTo(acksBefore);
                assertThat(snapshot(database, "inbox_messages", firstId)).isEmpty();
                assertThat(snapshot(database, "inbox_messages", secondId)).isEmpty();
            } finally {
                sql.execute("ALTER ROLE notification_app LOGIN");
            }
            await(() -> inboxFor(firstId) == 1 && inboxFor(secondId) == 1);
            await(() -> queueStats().path("messages").asInt(-1) == 0 && ackCount() >= acksBefore + 2);
            assertThat(snapshot(database, "notification_tasks", firstId)).hasSize(1);
            assertThat(snapshot(database, "notification_tasks", secondId)).hasSize(1);
        }
    }

    @Test
    void rejectsInvalidConfigurationAndKeepsProductionDisabled(@TempDir Path directory) throws Exception {
        var valid = runtimeProperties(directory);
        for (String invalidCase : List.of("password", "retention", "key-file")) {
            var invalid = new LinkedHashMap<>(valid);
            invalid.remove("notification.consumer." + invalidCase);
            assertThatThrownBy(() -> startApp("test", invalid)).hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
        Files.writeString(directory.resolve("key"), "not base64!");
        assertThatThrownBy(() -> startApp("test", valid)).hasRootCauseInstanceOf(IllegalArgumentException.class);
        try (var prod = startApp("production", valid)) {
            assertThat(prod.getBeansOfType(NotificationConsumer.class)).isEmpty();
        }
    }

    private static Map<String, String> runtimeProperties(Path directory) throws IOException {
        Path keyFile = directory.resolve("key");
        Files.writeString(keyFile, Base64.getEncoder().encodeToString(KEY));
        return Map.ofEntries(
                Map.entry("notification.consumer.enabled", "true"),
                Map.entry("notification.consumer.host", RABBIT.getHost()),
                Map.entry("notification.consumer.port", RABBIT.getMappedPort(5672).toString()),
                Map.entry("notification.consumer.password", CONSUMER_PASSWORD),
                Map.entry("notification.consumer.prefetch", "1"),
                Map.entry("notification.consumer.retention", "10m"),
                Map.entry("notification.consumer.inline-limit", "2048"),
                Map.entry("notification.consumer.key-id", "test-v1"),
                Map.entry("notification.consumer.key-file", keyFile.toString()),
                Map.entry("notification.consumer.channels", "internal"));
    }

    private static ConfigurableApplicationContext startApp(String profile, Map<String, String> settings) {
        var arguments = new LinkedHashMap<>(settings);
        arguments.put("spring.datasource.url", POSTGRES.getJdbcUrl());
        arguments.put("spring.datasource.username", "notification_app");
        arguments.put("spring.datasource.password", APP_PASSWORD);
        arguments.put("spring.datasource.hikari.connection-timeout", "500");
        arguments.put("spring.flyway.user", "notification_migrator");
        arguments.put("spring.flyway.password", MIGRATION_PASSWORD);
        return new SpringApplicationBuilder(NotificationApplication.class).profiles(profile).run(
                arguments.entrySet().stream().map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                        .toArray(String[]::new));
    }

    private static boolean waitingForQuarantineLock(java.sql.Connection database) throws SQLException {
        try (var sql = database.createStatement(); var result = sql.executeQuery("""
                SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE usename = 'notification_app'
                    AND wait_event_type = 'Lock' AND query LIKE '%INSERT INTO notification.notification_quarantine%')
                """)) {
            return result.next() && result.getBoolean(1);
        }
    }

    private static JsonNode queueStats() throws Exception {
        return management("/api/queues/%2F/" + QUEUE);
    }

    private static long ackCount() throws Exception {
        return queueStats().path("message_stats").path("ack").asLong();
    }

    private static int consumerPrefetch() throws Exception {
        for (JsonNode consumer : management("/api/consumers/%2F")) {
            if (QUEUE.equals(consumer.path("queue").path("name").asText())) {
                return consumer.path("prefetch_count").asInt(-1);
            }
        }
        return -1;
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static JsonNode management(String path) throws Exception {
        var uri = URI.create("http://" + RABBIT.getHost() + ":" + RABBIT.getMappedPort(15672) + path);
        var credentials = Base64.getEncoder().encodeToString(
                ("test-admin:" + ADMIN_PASSWORD).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var response = HTTP.send(HttpRequest.newBuilder(uri).header("Authorization", "Basic " + credentials).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return CanonicalNotificationJson.MAPPER.readTree(response.body());
    }

    private static List<String> snapshot(java.sql.Connection database, String table, String id) throws SQLException {
        String query = switch (table) {
            case "inbox_messages" -> "SELECT to_jsonb(i)::text FROM notification.inbox_messages i WHERE event_id = ?";
            case "notification_tasks" -> """
                    SELECT to_jsonb(t)::text FROM notification.notification_tasks t
                    JOIN notification.inbox_messages i USING (inbox_id)
                    WHERE i.event_id = ? ORDER BY t.task_id
                    """;
            default -> throw new IllegalArgumentException("Unsupported snapshot table");
        };
        try (var statement = database.prepareStatement(query)) {
            statement.setString(1, id);
            try (var result = statement.executeQuery()) {
                var rows = new java.util.ArrayList<String>();
                while (result.next()) {
                    rows.add(result.getString(1));
                }
                return rows;
            }
        }
    }

    private static void verifyConflictEvidence(java.sql.Connection database, JsonNode original, JsonNode conflict)
            throws Exception {
        String originalEnvelope = CanonicalNotificationJson.hash(original);
        String observedEnvelope = CanonicalNotificationJson.hash(conflict);
        try (var statement = database.prepareStatement("""
                SELECT original_hash, observed_hash, amqp_metadata::text, encrypted_raw_body, fingerprint, byte_size
                FROM notification.notification_quarantine
                WHERE event_id = ? AND amqp_metadata->>'observed_envelope_hash' = ?
                """)) {
            statement.setString(1, original.path("eventId").asText());
            statement.setString(2, observedEnvelope);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(original.path("payloadHash").asText());
                assertThat(rows.getString(2)).isEqualTo(conflict.path("payloadHash").asText());
                var metadata = CanonicalNotificationJson.MAPPER.readTree(rows.getString(3));
                assertThat(metadata.path("original_envelope_hash").asText()).isEqualTo(originalEnvelope);
                assertThat(metadata.path("body_event_id").asText()).isEqualTo(original.path("eventId").asText());
                assertThat(metadata.path("message_id").asText()).isEqualTo(original.path("eventId").asText());
                assertThat(metadata.path("correlation_id").asText()).isEqualTo(conflict.path("correlationId").asText());
                assertThat(new QuarantineCipher("test-v1", KEY).restore(rows.getBytes(4), rows.getString(5),
                        rows.getLong(6))).isEqualTo(NotificationEventValidatorTests.delivery(conflict).getBody());
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM notification." + table).query(Long.class).single();
    }

    private long inboxFor(String eventId) {
        return jdbc.sql("SELECT count(*) FROM notification.inbox_messages WHERE event_id = :eventId")
                .param("eventId", eventId).query(Long.class).single();
    }

    private NotificationConsumer worker(int limit) {
        return new NotificationConsumer(factory(NotificationDeliveryHandler.CONSUMER_NAME, CONSUMER_PASSWORD),
                handler, quarantine, 1, limit, Duration.ofMinutes(10), List.of());
    }

    private static java.sql.Connection adminDatabase() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void publishRaw(Channel channel, String id, byte[] raw) throws Exception {
        var properties = new com.rabbitmq.client.AMQP.BasicProperties.Builder().messageId(id).deliveryMode(2).build();
        channel.basicPublish("row.events.v1", "order.confirmed.v1", true, properties, raw);
        channel.waitForConfirmsOrDie(5000);
    }

    private NotificationDeliveryHandler.Result handle(Channel channel, Delivery delivery) throws Exception {
        OffsetDateTime now = OffsetDateTime.now();
        return handler.handle(channel, delivery, now, now.plusMinutes(10),
                event -> List.of(new TaskRepository.PlannedTask(event.eventType(), "internal", "{}", now)));
    }

    private static void publish(Channel channel, JsonNode fixture) throws Exception {
        Delivery delivery = NotificationEventValidatorTests.delivery(fixture);
        channel.basicPublish(delivery.getEnvelope().getExchange(), delivery.getEnvelope().getRoutingKey(), true,
                delivery.getProperties(), delivery.getBody());
        channel.waitForConfirmsOrDie(5000);
    }

    private static Delivery receive(Channel channel) throws Exception {
        for (int attempt = 0; attempt < 40; attempt++) {
            GetResponse got = channel.basicGet(QUEUE, false);
            if (got != null) {
                return new Delivery(got.getEnvelope(), got.getProps(), got.getBody());
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Expected delivery on test quorum queue");
    }

    private static Connection connect(String user, String password) throws Exception {
        return factory(user, password).newConnection();
    }

    private static ConnectionFactory factory(String user, String password) {
        var factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(5672));
        factory.setUsername(user);
        factory.setPassword(password);
        factory.setAutomaticRecoveryEnabled(false);
        return factory;
    }
}
