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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    static final GenericContainer<?> RABBIT = rabbit(NETWORK);

    @Container
    static final GenericContainer<?> TOPOLOGY = topology(NETWORK, RABBIT);

    private static GenericContainer<?> rabbit(Network network) {
        return new GenericContainer<>(
                "rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173")
                .withNetwork(network).withNetworkAliases("rabbitmq").withExposedPorts(5672, 15672)
                .withEnv("RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS", "-rabbit collect_statistics_interval 1000")
                .withEnv("RABBITMQ_DEFAULT_USER", "test-admin").withEnv("RABBITMQ_DEFAULT_PASS", ADMIN_PASSWORD)
                .waitingFor(Wait.forHttp("/api/overview").forPort(15672).withBasicCredentials("test-admin", ADMIN_PASSWORD));
    }

    private static GenericContainer<?> topology(Network network, GenericContainer<?> broker) {
        return new GenericContainer<>(
                "python:3.13-alpine@sha256:2d9aefe2fef018a7eb2c13064c89c71929800fd2e5dccdbf52ea5da5bb8d929a")
                .dependsOn(broker).withNetwork(network)
                .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/topology.py"), "/app/topology.py")
                .withEnv("RABBITMQ_ADMIN_USERNAME", "test-admin").withEnv("RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD)
                .withEnv("RABBITMQ_PUBLISHER_PASSWORD", PUBLISHER_PASSWORD)
                .withEnv("RABBITMQ_CONSUMER_PASSWORD", CONSUMER_PASSWORD)
                .withEnv("RABBITMQ_QUEUE_MAX_LENGTH_BYTES", "16384")
                .withCommand("sh", "-ec", "python /app/topology.py provision && python /app/topology.py check && sleep infinity")
                .waitingFor(Wait.forLogMessage(".*RabbitMQ topology and service permissions are ready.*\\n", 1));
    }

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
        return runtimeProperties(directory, RABBIT);
    }

    private static Map<String, String> runtimeProperties(Path directory, GenericContainer<?> broker) throws IOException {
        Path keyFile = directory.resolve("key");
        Files.writeString(keyFile, Base64.getEncoder().encodeToString(KEY));
        return Map.ofEntries(
                Map.entry("notification.consumer.enabled", "true"),
                Map.entry("notification.consumer.host", broker.getHost()),
                Map.entry("notification.consumer.port", broker.getMappedPort(5672).toString()),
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
        return consumerPrefetch(RABBIT);
    }

    private static int consumerPrefetch(GenericContainer<?> broker) throws Exception {
        for (JsonNode consumer : management(broker, "/api/consumers/%2F")) {
            if (QUEUE.equals(consumer.path("queue").path("name").asText())) {
                return consumer.path("prefetch_count").asInt(-1);
            }
        }
        return -1;
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static JsonNode management(String path) throws Exception {
        return management(RABBIT, path);
    }

    private static JsonNode management(GenericContainer<?> broker, String path) throws Exception {
        var uri = URI.create("http://" + broker.getHost() + ":" + broker.getMappedPort(15672) + path);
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

    @Test
    void orderPublisherReplaysSameWireEventAfterCrashBeforeMark(@TempDir Path directory) throws Exception {
        Path jar = Path.of("../order-service/target/order-service-0.0.1-SNAPSHOT.jar").toAbsolutePath();
        if ("true".equalsIgnoreCase(System.getenv("CI"))) {
            assertThat(jar).as("Order boot jar from the Maven reactor").isRegularFile();
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(jar),
                "Run Maven verify from the reactor to build the Order executable first");
        String orderDbUrl = POSTGRES.getJdbcUrl().replace("/notification_db", "/order_db");
        try (var server = adminDatabase(); var sql = server.createStatement()) {
            sql.execute("CREATE DATABASE order_db");
        }
        var event = (ObjectNode) NotificationEventValidatorTests.fixture("order-confirmed.json");
        UUID eventId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        event.put("eventId", eventId.toString()).put("commandId", commandId.toString());
        String orderId = event.path("aggregateId").asText();

        try (var app = startApp("test", runtimeProperties(directory));
             var admin = connect("test-admin", ADMIN_PASSWORD);
             var observer = admin.createChannel();
             var database = DriverManager.getConnection(orderDbUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = database.createStatement()) {
            String observe = observer.queueDeclare().getQueue();
            observer.queueBind(observe, "row.events.v1", "order.confirmed.v1");
            long before = ackCount();
            Process first = orderProcess(jar, orderDbUrl, directory.resolve("order-first.log"));
            GetResponse initial;
            String orderBefore;
            try {
                sql.execute("""
                        CREATE FUNCTION test_suppress_publish_mark() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF NEW.publish_status = 'PUBLISHED' THEN RETURN NULL; END IF;
                            RETURN NEW;
                        END;
                        $$
                        """);
                sql.execute("""
                        CREATE TRIGGER test_suppress_publish_mark BEFORE UPDATE OF publish_status ON outbox_events
                        FOR EACH ROW EXECUTE FUNCTION test_suppress_publish_mark()
                        """);
                seedOrderOutbox(database, event, eventId, commandId);
                orderBefore = scalar(sql, "SELECT to_jsonb(o)::text FROM orders o");
                initial = observe(observer, observe);
                await(() -> inboxFor(eventId.toString()) == 1 && ackCount() > before);
                assertThat(scalar(sql, "SELECT publish_status FROM outbox_events")).isEqualTo("NEW");
                assertThat(scalar(sql, "SELECT attempt_count::text FROM outbox_events")).isEqualTo("1");
            } finally {
                stopOrder(first);
            }

            sql.execute("DROP TRIGGER test_suppress_publish_mark ON outbox_events");
            // Advance only the test's lease clock so the second process can reclaim immediately.
            sql.execute("""
                    UPDATE outbox_events SET lease_until = clock_timestamp() - interval '1 second',
                        next_attempt_at = clock_timestamp()
                    """);
            Process restarted = orderProcess(jar, orderDbUrl, directory.resolve("order-restarted.log"));
            try {
                var replay = observe(observer, observe);
                assertThat(initial.getProps().getMessageId()).isEqualTo(eventId.toString());
                assertThat(replay.getProps().getMessageId()).isEqualTo(eventId.toString());
                assertThat(replay.getBody()).isEqualTo(initial.getBody());
                var wire = CanonicalNotificationJson.MAPPER.readTree(replay.getBody());
                assertThat(wire).isEqualTo(event);
                assertThat(wire.path("payloadHash").asText()).isEqualTo(CanonicalNotificationJson.hash(wire.path("payload")));
                assertThat(replay.getEnvelope().getRoutingKey()).isEqualTo("order.confirmed.v1");
                await(() -> "PUBLISHED".equals(scalar(sql, "SELECT publish_status FROM outbox_events"))
                        && ackCount() >= before + 2);
                assertThat(scalar(sql, "SELECT attempt_count::text FROM outbox_events")).isEqualTo("2");
                assertThat(inboxFor(eventId.toString())).isEqualTo(1);
                try (var notificationDb = adminDatabase()) {
                    assertThat(snapshot(notificationDb, "notification_tasks", eventId.toString())).hasSize(1);
                    assertThat(quarantineCount(notificationDb, eventId.toString())).isZero();
                }
                assertThat(scalar(sql, "SELECT to_jsonb(o)::text FROM orders o")).isEqualTo(orderBefore);
                assertThat(scalar(sql, "SELECT status FROM orders o")).isEqualTo("CONFIRMED");
                assertThat(scalar(sql, "SELECT count(*)::text FROM outbox_events")).isEqualTo("1");
            } finally {
                stopOrder(restarted);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workerRecoversAnAckedTaskAcrossProcessDeath(boolean afterReceipt, @TempDir Path directory) throws Exception {
        runRecovery("CONFIRMED", afterReceipt, directory);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "EXPIRED"})
    void terminalOrderSurvivesProviderFailureAndRecovery(String status, @TempDir Path directory) throws Exception {
        runRecovery(status, false, directory);
    }

    private void runRecovery(String status, boolean afterReceipt, Path directory) throws Exception {
        Path jar = Path.of("../order-service/target/order-service-0.0.1-SNAPSHOT.jar").toAbsolutePath();
        if ("true".equalsIgnoreCase(System.getenv("CI"))) {
            assertThat(jar).as("Order boot jar from the Maven reactor").isRegularFile();
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(jar),
                "Run Maven verify from the reactor to build the Order executable first");
        // Fresh broker per case gives this one Outbox event exclusive use of the production queue name.
        try (var network = Network.newNetwork(); var broker = rabbit(network);
             var provisioning = topology(network, broker)) {
            provisioning.start();
            recoverAcknowledgedTask(status, afterReceipt, directory, jar, broker);
        }
    }

    private void recoverAcknowledgedTask(String status, boolean afterReceipt, Path directory, Path jar,
                                         GenericContainer<?> broker) throws Exception {
        String terminal = status.toLowerCase(java.util.Locale.ROOT);
        String databaseName = "order_worker_" + terminal + (afterReceipt ? "_after" : "_before");
        String url = POSTGRES.getJdbcUrl().replace("/notification_db", "/" + databaseName);
        try (var database = adminDatabase(); var sql = database.createStatement()) {
            sql.execute("CREATE DATABASE " + databaseName);
        }

        var event = (ObjectNode) NotificationEventValidatorTests.fixture("order-" + terminal + ".json");
        assertThat(event.path("payload").path("status").asText()).isEqualTo(status);
        assertThat(event.path("payload").path("orderId")).isEqualTo(event.path("aggregateId"));
        assertThat(CanonicalNotificationJson.hash(event.path("payload"))).isEqualTo(event.path("payloadHash").asText());
        UUID eventId = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        String id = eventId.toString();
        event.put("eventId", id).put("commandId", command.toString());
        String notificationId = "notification:" + id + ":" + event.path("eventType").asText() + ":internal";
        try (var admin = factory(broker, "test-admin", ADMIN_PASSWORD).newConnection();
             var monitor = admin.createChannel();
             var notificationDb = adminDatabase(); var sql = notificationDb.createStatement();
             var orderDb = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             var orderSql = orderDb.createStatement()) {
            var initialQueue = monitor.queueDeclarePassive(QUEUE);
            assertThat(initialQueue.getMessageCount()).isZero();
            assertThat(initialQueue.getConsumerCount()).isZero();
            var first = notificationProcess(directory, "first", 4, broker);
            Process publisher = null;
            long oldPid = first.pid();
            String orderSnapshot;
            String outboxSnapshot;
            String originalReceipt;
            WorkerState abandoned;
            try {
                await(() -> consumerPrefetch(broker) == 1);
                sql.execute("SELECT pg_advisory_lock(65002)");
                installWorkerCut(sql, afterReceipt);
                publisher = orderProcess(jar, url, directory.resolve("order.log"), broker);
                seedOrderOutbox(orderDb, event, eventId, command);
                await(() -> "PUBLISHED".equals(scalar(orderSql, "SELECT publish_status FROM outbox_events"))
                        && recoveryAcknowledged(recoveryQueueStats(broker)) && inboxFor(id) == 1);
                await(() -> "true".equals(scalar(sql, """
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE usename = 'notification_app'
                            AND wait_event = 'advisory')::text
                        """)));
                assertThat(recoveryAcknowledged(recoveryQueueStats(broker)))
                        .as("one delivery and one ACK on the drained recovery queue").isTrue();
                abandoned = workerState(notificationDb, id);
                assertThat(abandoned.status()).isEqualTo("SENDING");
                assertThat(abandoned.attempt()).isEqualTo(1);
                assertThat(abandoned.token()).isNotNull();
                assertThat(abandoned.lease()).isAfter(abandoned.started());
                assertThat(abandoned.retry()).isAfter(abandoned.started());
                assertThat(abandoned.outcome()).isNull();
                originalReceipt = receipt(notificationDb, notificationId);
                if (afterReceipt) assertThat(originalReceipt).isNotNull();
                else assertThat(originalReceipt).isNull();
                assertThat(scalar(orderSql, "SELECT status FROM orders")).isEqualTo(status);
                assertTaskIdentity(sql, abandoned.taskId(), notificationId);
                orderSnapshot = onlyRow(orderSql, "orders");
                outboxSnapshot = onlyRow(orderSql, "outbox_events");
            } finally {
                stopOrder(first);
                if (publisher != null) stopOrder(publisher);
                assertThat(first.isAlive()).isFalse();
                sql.execute("SELECT pg_advisory_unlock(65002)");
                removeWorkerCut(sql, afterReceipt);
            }
            // With both original processes gone, an unacked delivery would be back
            // on the queue. No publisher is started during worker recovery.
            await(() -> monitor.queueDeclarePassive(QUEUE).getConsumerCount() == 0);
            assertThat(monitor.queueDeclarePassive(QUEUE).getMessageCount()).isZero();
            System.out.printf("D2 cut=%s stopped pid=%d brokerAckDelta=1 receiptCommitted=%s attempt=%d lease=%s retry=%s%n",
                    afterReceipt ? "after-receipt" : "before-effect", oldPid, originalReceipt != null,
                    abandoned.attempt(), abandoned.lease(), abandoned.retry());
            Process restarted = null;
            try {
                if (!afterReceipt) {
                    sql.execute("SELECT pg_advisory_lock(65003)");
                    installOnceOnlyProviderFault(sql, notificationId);
                }
                restarted = notificationProcess(directory, "restarted", 4, broker);
                assertThat(restarted.pid()).isNotEqualTo(oldPid);
                await(() -> consumerPrefetch(broker) == 1);
                if (!afterReceipt) {
                    // Attempt 2 failed. Hold the next receipt INSERT until we have observed S1.
                    await(() -> "true".equals(scalar(sql, """
                            SELECT EXISTS (SELECT FROM pg_locks WHERE locktype='advisory'
                                AND classid=0 AND objid=65003 AND NOT granted)::text
                            """)));
                    assertThat(scalar(sql, """
                            SELECT a.outcome FROM notification.notification_attempts a
                            JOIN notification.notification_attempts retry USING (task_id)
                            WHERE a.task_id='%s' AND a.sequence_no=2 AND a.finished_at IS NOT NULL
                              AND retry.sequence_no=3 AND retry.started_at >= a.retry_not_before
                            """.formatted(abandoned.taskId()))).isEqualTo("UNKNOWN");
                    assertThat(receipt(notificationDb, notificationId)).isNull();
                    assertTaskIdentity(sql, abandoned.taskId(), notificationId);
                    assertThat(snapshot(notificationDb, "notification_tasks", id)).hasSize(1);
                    assertThat(onlyRow(orderSql, "orders")).isEqualTo(orderSnapshot);
                    assertThat(onlyRow(orderSql, "outbox_events")).isEqualTo(outboxSnapshot);
                    sql.execute("SELECT pg_advisory_unlock(65003)");
                }
                await(() -> "SENT".equals(workerState(notificationDb, id).status()));
                assertThat(restarted.isAlive()).isTrue();
                var complete = workerState(notificationDb, id);
                assertThat(complete.taskId()).isEqualTo(abandoned.taskId());
                assertThat(complete.attempt()).isEqualTo(afterReceipt ? 2 : 3);
                assertThat(complete.token()).isNull();
                assertThat(complete.lease()).isNull();
                assertThat(complete.retry()).isEqualTo(abandoned.retry());
                assertThat(complete.outcome()).isEqualTo("UNKNOWN");
                String finishedReceipt = receipt(notificationDb, notificationId);
                assertThat(finishedReceipt).isNotNull();
                if (afterReceipt) assertThat(finishedReceipt).isEqualTo(originalReceipt);
                assertThat(monitor.queueDeclarePassive(QUEUE).getMessageCount()).isZero();
                assertThat(snapshot(notificationDb, "notification_tasks", id)).hasSize(1);
                assertThat(inboxFor(id)).isEqualTo(1);
                assertThat(recoveryAcknowledged(recoveryQueueStats(broker)))
                        .as("one delivery and one ACK on the drained recovery queue").isTrue();
                assertTaskIdentity(sql, complete.taskId(), notificationId);
                assertThat(scalar(sql, "SELECT provider_reference FROM notification.notification_tasks WHERE task_id='"
                        + complete.taskId() + "'")).isEqualTo(finishedReceipt);
                assertThat(onlyRow(orderSql, "orders")).isEqualTo(orderSnapshot);
                assertThat(onlyRow(orderSql, "outbox_events")).isEqualTo(outboxSnapshot);
                Path log = directory.resolve("restarted.log");
                await(() -> Files.readString(log).contains("Notification worker reconciling taskId=" + complete.taskId()
                        + " eventId=" + id));
                String logs = Files.readString(log);
                assertThat(logs).contains("recovered taskId=" + complete.taskId() + " eventId=" + id)
                        .doesNotContain("Injected provider fixture failure", event.path("payload").toString(),
                                APP_PASSWORD, CONSUMER_PASSWORD);
                if (!afterReceipt) {
                    assertThat(logs).contains("retry taskId=" + complete.taskId() + " eventId=" + id + " outcome=UNKNOWN");
                }
                if (!afterReceipt) {
                    System.out.printf("C08 %s provider=UNKNOWN->SENT Order/Outbox S0=S1=S2 events=1 receipts=1%n",
                            status);
                }
                System.out.printf("D2 restarted pid=%d taskId=%s eventId=%s attempts=%d status=SENT ackDelta=1%n",
                        restarted.pid(), complete.taskId(), id, complete.attempt());

            } finally {
                try {
                    if (restarted != null) stopOrder(restarted);
                } finally {
                    if (!afterReceipt) {
                        sql.execute("""
                                SELECT pg_advisory_unlock_all();
                                DROP TRIGGER IF EXISTS d2_fault ON notification.notification_provider_receipts;
                                DROP FUNCTION IF EXISTS notification.d2_fault();
                                DROP SEQUENCE IF EXISTS notification.d2_fault_once
                                """);
                    }
                }
            }
        }
    }

    private static String onlyRow(java.sql.Statement sql, String table) throws SQLException {
        try (var rows = sql.executeQuery("SELECT to_jsonb(o)::text FROM " + table + " o")) {
            assertThat(rows.next()).as("expected a row in %s", table).isTrue();
            String snapshot = rows.getString(1);
            assertThat(rows.next()).as("duplicate row in %s", table).isFalse();
            return snapshot;
        }
    }

    private static void assertTaskIdentity(java.sql.Statement sql, UUID taskId, String notificationId)
            throws SQLException {
        assertThat(scalar(sql, "SELECT notification_id FROM notification.notification_tasks WHERE task_id='"
                + taskId + "'")).isEqualTo(notificationId);
    }

    private static JsonNode recoveryQueueStats(GenericContainer<?> broker) throws Exception {
        return management(broker, "/api/queues/%2F/" + QUEUE);
    }

    private static boolean recoveryAcknowledged(JsonNode queue) {
        return acknowledgedOnDrainedQueue(queue, 1);
    }

    private static boolean acknowledgedOnDrainedQueue(JsonNode queue, long expected) {
        var stats = queue.path("message_stats");
        // ACK and delivery must both be present. An omitted redeliver counter is
        // normal when RabbitMQ has recorded no redelivery for this fresh queue.
        return stats.path("ack").asLong(-1) == expected
                && stats.path("deliver_get").asLong(-1) == expected
                && (!stats.has("redeliver") || stats.path("redeliver").asLong(-1) == 0)
                && queue.path("messages").asLong(-1) == 0
                && queue.path("messages_ready").asLong(-1) == 0
                && queue.path("messages_unacknowledged").asLong(-1) == 0;
    }

    @Test
    void recoveryRequiresAnObservedAckAndDeliveryFromTheFreshQueue() throws Exception {
        var queue = (ObjectNode) CanonicalNotificationJson.MAPPER.readTree("""
                {"messages":0,"messages_ready":0,"messages_unacknowledged":0,
                 "message_stats":{"deliver_get":1}}
                """);
        assertThat(recoveryAcknowledged(queue)).isFalse();
        var stats = (ObjectNode) queue.get("message_stats");
        stats.put("ack", 1);
        assertThat(recoveryAcknowledged(queue)).isTrue();
        stats.put("ack", 2);
        assertThat(recoveryAcknowledged(queue)).isFalse();
        stats.put("ack", 1).put("redeliver", 1);
        assertThat(recoveryAcknowledged(queue)).isFalse();
        stats.remove("redeliver");
        stats.put("deliver_get", 2);
        assertThat(recoveryAcknowledged(queue)).isFalse();
    }

    @Test
    void replayFixtureWithinRetentionDoesNotDuplicateDurableWork(@TempDir Path directory) throws Exception {
        try (var network = Network.newNetwork(); var broker = rabbit(network);
             var provisioning = topology(network, broker)) {
            provisioning.start();
            verifyReplayWithinFixtureRetention(directory, broker);
        }
    }

    private void verifyReplayWithinFixtureRetention(Path directory, GenericContainer<?> broker) throws Exception {
        var event = (ObjectNode) NotificationEventValidatorTests.fixture("order-confirmed.json");
        String id = UUID.randomUUID().toString();
        event.put("eventId", id);
        String notificationId = "notification:" + id + ":OrderConfirmed:internal";
        var runtime = notificationProcess(directory, "replay", 4, broker);
        try (var database = adminDatabase();
             var sender = factory(broker, "order-outbox-publisher", PUBLISHER_PASSWORD).newConnection();
             var output = sender.createChannel(); var sql = database.createStatement()) {
            await(() -> consumerPrefetch(broker) == 1);
            output.confirmSelect();
            publish(output, event);
            await(() -> acknowledgedOnDrainedQueue(recoveryQueueStats(broker), 1)
                    && receipt(database, notificationId) != null);
            await(() -> "SENT".equals(workerState(database, id).status()));
            var original = workerState(database, id);
            String originalReceipt = receipt(database, notificationId);
            var beforeSnapshot = snapshot(database, "inbox_messages", id);
            assertThat(scalar(sql, "SELECT (retain_until > clock_timestamp())::text FROM notification.inbox_messages "
                    + "WHERE event_id = '" + id + "'")).isEqualTo("true");
            assertThat(scalar(sql, "SELECT extract(epoch FROM retain_until-received_at)::integer::text "
                    + "FROM notification.inbox_messages WHERE event_id = '" + id + "'")).isEqualTo("600");
            publish(output, event);
            await(() -> acknowledgedOnDrainedQueue(recoveryQueueStats(broker), 2));
            try (var admin = factory(broker, "test-admin", ADMIN_PASSWORD).newConnection();
                 var monitor = admin.createChannel()) {
                assertThat(monitor.queueDeclarePassive(QUEUE).getMessageCount()).isZero();
            }
            assertThat(inboxFor(id)).isEqualTo(1);
            assertThat(snapshot(database, "inbox_messages", id)).isEqualTo(beforeSnapshot);
            assertThat(snapshot(database, "notification_tasks", id)).hasSize(1);
            assertThat(workerState(database, id)).isEqualTo(original);
            assertThat(receipt(database, notificationId)).isEqualTo(originalReceipt);
            Path log = directory.resolve("replay.log");
            await(() -> Files.readString(log).contains("Notification worker metrics pending=0 unknown=0"));
            assertThat(Files.readAllLines(log).stream().filter(line -> line.contains("worker metrics")))
                    .allSatisfy(line -> assertThat(line).doesNotContain(id, original.taskId().toString()));
            System.out.printf("D2 replay fixture retentionSeconds=600 ackDelta=2 eventId=%s taskId=%s attempts=1%n",
                    id, original.taskId());
        } finally {
            stopOrder(runtime);
        }
    }

    private static void installWorkerCut(java.sql.Statement sql, boolean afterReceipt) throws SQLException {
        sql.execute("""
                CREATE FUNCTION notification.d2_cut() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_advisory_xact_lock(65002); RETURN NEW; END;
                $$
                """);
        sql.execute(afterReceipt ? """
                CREATE TRIGGER d2_cut BEFORE UPDATE ON notification.notification_tasks
                FOR EACH ROW WHEN (NEW.status = 'SENT') EXECUTE FUNCTION notification.d2_cut()
                """ : """
                CREATE TRIGGER d2_cut BEFORE INSERT ON notification.notification_provider_receipts
                FOR EACH ROW EXECUTE FUNCTION notification.d2_cut()
                """);
    }

    private static void removeWorkerCut(java.sql.Statement sql, boolean afterReceipt) throws SQLException {
        sql.execute(afterReceipt ? "DROP TRIGGER IF EXISTS d2_cut ON notification.notification_tasks"
                : "DROP TRIGGER IF EXISTS d2_cut ON notification.notification_provider_receipts");
        sql.execute("DROP FUNCTION IF EXISTS notification.d2_cut()");
    }

    private static void installOnceOnlyProviderFault(java.sql.Statement sql, String notificationId) throws SQLException {
        sql.execute("""
                CREATE SEQUENCE notification.d2_fault_once;
                GRANT USAGE ON SEQUENCE notification.d2_fault_once TO notification_app;
                CREATE FUNCTION notification.d2_fault() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF nextval('notification.d2_fault_once') = 1 THEN
                    RAISE EXCEPTION 'Injected provider fixture failure';
                  END IF;
                  PERFORM pg_advisory_xact_lock(65003);
                  RETURN NEW;
                END;
                $$;
                CREATE TRIGGER d2_fault BEFORE INSERT ON notification.notification_provider_receipts
                FOR EACH ROW WHEN (NEW.notification_id = %s) EXECUTE FUNCTION notification.d2_fault()
                """.formatted(sql.enquoteLiteral(notificationId)));
    }

    private static Process notificationProcess(Path directory, String name, int leaseSeconds) throws IOException {
        return notificationProcess(directory, name, leaseSeconds, RABBIT);
    }

    private static Process notificationProcess(Path directory, String name, int leaseSeconds,
                                               GenericContainer<?> broker) throws IOException {
        var properties = new LinkedHashMap<>(runtimeProperties(directory, broker));
        properties.put("spring.profiles.active", "test");
        properties.put("spring.datasource.url", POSTGRES.getJdbcUrl());
        properties.put("spring.datasource.username", "notification_app");
        properties.put("spring.datasource.password", APP_PASSWORD);
        properties.put("spring.flyway.user", "notification_migrator");
        properties.put("spring.flyway.password", MIGRATION_PASSWORD);
        properties.put("notification.worker.enabled", "true");
        properties.put("notification.worker.poll-interval", "100ms");
        properties.put("notification.worker.lease", leaseSeconds + "s");
        properties.put("logging.level.com.example.orderworkflow.notification.worker", "DEBUG");
        var command = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                NotificationApplication.class.getName()));
        properties.forEach((key, value) -> command.add("--" + key + "=" + value));
        return new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(directory.resolve(name + ".log").toFile()).start();
    }

    private record WorkerState(UUID taskId, String status, int attempt, UUID token, java.time.OffsetDateTime lease,
                               java.time.OffsetDateTime started, java.time.OffsetDateTime retry, String outcome) {
    }

    private static WorkerState workerState(java.sql.Connection database, String id) throws SQLException {
        try (var statement = database.prepareStatement("""
                SELECT t.task_id, t.status, t.attempt_count, t.claim_token, t.lease_until,
                       a.started_at, a.retry_not_before, a.outcome
                FROM notification.notification_tasks t
                JOIN notification.inbox_messages i USING (inbox_id)
                JOIN notification.notification_attempts a USING (task_id)
                WHERE i.event_id = ? AND a.sequence_no = 1
                """)) {
            statement.setString(1, id);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("Expected first durable worker attempt");
                return new WorkerState(result.getObject(1, UUID.class), result.getString(2), result.getInt(3),
                        result.getObject(4, UUID.class), result.getObject(5, java.time.OffsetDateTime.class),
                        result.getObject(6, java.time.OffsetDateTime.class),
                        result.getObject(7, java.time.OffsetDateTime.class), result.getString(8));
            }
        }
    }

    private static String receipt(java.sql.Connection database, String notificationId) throws SQLException {
        try (var statement = database.prepareStatement("""
                SELECT receipt_id::text FROM notification.notification_provider_receipts WHERE notification_id = ?
                """)) {
            statement.setString(1, notificationId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return null;
                String id = result.getString(1);
                assertThat(result.next()).as("one receipt for the notification ID").isFalse();
                return id;
            }
        }
    }

    private static Process orderProcess(Path jar, String databaseUrl, Path log) throws IOException, InterruptedException {
        return orderProcess(jar, databaseUrl, log, RABBIT);
    }

    private static Process orderProcess(Path jar, String databaseUrl, Path log,
                                        GenericContainer<?> broker) throws IOException, InterruptedException {
        var command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString(), "--server.port=0",
                "--spring.datasource.url=" + databaseUrl,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.rabbitmq.host=" + broker.getHost(),
                "--spring.rabbitmq.port=" + broker.getMappedPort(5672),
                "--spring.rabbitmq.username=order-outbox-publisher",
                "--spring.rabbitmq.password=" + PUBLISHER_PASSWORD,
                "--logging.level.org.springframework.boot.availability.ApplicationAvailabilityBean=DEBUG",
                "--order.outbox.publisher.enabled=true",
                "--order.outbox.publisher.lease=30s");
        return OrderReadiness.start(new ProcessBuilder(command), log, java.time.Duration.ofSeconds(45));
    }

    private static void stopOrder(Process order) throws InterruptedException {
        order.destroyForcibly();
        assertThat(order.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    private static String scalar(java.sql.Statement statement, String query) throws SQLException {
        try (var rows = statement.executeQuery(query)) {
            return rows.next() ? rows.getString(1) : null;
        }
    }

    private static GetResponse observe(Channel observer, String queue) throws Exception {
        for (int attempt = 0; attempt < 300; attempt++) {
            var delivery = observer.basicGet(queue, true);
            if (delivery != null) {
                return delivery;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Expected a copy on the test observer queue from the real Order Publisher");
    }

    private static void seedOrderOutbox(java.sql.Connection db, JsonNode event, UUID eventId, UUID commandId)
            throws SQLException {
        var at = OffsetDateTime.parse(event.path("occurredAt").asText());
        String orderId = event.path("aggregateId").asText();
        String correlation = event.path("correlationId").asText();
        long version = event.path("aggregateVersion").asLong();
        String status = event.path("payload").path("status").asText();
        boolean confirmed = "CONFIRMED".equals(status);
        boolean failed = "FAILED".equals(status);
        boolean expired = "EXPIRED".equals(status);
        OffsetDateTime created = expired ? at.minusMinutes(15).minusSeconds(10) : at.minusMinutes(1);
        db.setAutoCommit(false);
        try (var order = db.prepareStatement("""
                INSERT INTO orders(order_id, customer_id, client_id, store_id, status, total_amount, currency,
                    reservation_id, correlation_id, created_at, updated_at, expire_at, version, confirmed_at, terminal_at,
                    failed_at, expired_at, failure_reason_code, reservation_status, reservation_verified,
                    capture_status, capture_verified, payment_id, captured_amount, captured_currency)
                VALUES (?, 'fixture-buyer', 'fixture-client', 'fixture-store', ?, 1, 'VND',
                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, true, ?, ?, ?, ?, ?)
                """);
             var outbox = db.prepareStatement("""
                INSERT INTO outbox_events(event_id,event_type,order_id,aggregate_id,aggregate_version,command_id,
                    correlation_id,occurred_at,payload,payload_hash,envelope,exchange_name,routing_key,next_attempt_at,created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb),
                    'row.events.v1',?,clock_timestamp(),?)
                """)) {
            order.setString(1, orderId);
            order.setString(2, status);
            order.setString(3, "fixture-reservation-" + orderId);
            order.setString(4, correlation);
            order.setObject(5, created);
            order.setObject(6, at);
            order.setObject(7, created.plusMinutes(15));
            order.setLong(8, version);
            order.setObject(9, confirmed ? at : null);
            order.setObject(10, at);
            order.setObject(11, failed ? at : null);
            order.setObject(12, expired ? at : null);
            order.setString(13, event.path("payload").path("reasonCode").asText(null));
            order.setString(14, confirmed ? "COMMITTED" : "RELEASED");
            order.setString(15, confirmed ? "SUCCEEDED" : failed ? "FAILED" : "NOT_STARTED");
            order.setBoolean(16, !expired);
            order.setString(17, expired ? null : "fixture-payment-" + orderId);
            order.setBigDecimal(18, confirmed ? java.math.BigDecimal.ONE : null);
            order.setString(19, confirmed ? "VND" : null);
            order.executeUpdate();
            outbox.setObject(1, eventId);
            outbox.setString(2, event.path("eventType").asText());
            outbox.setString(3, orderId);
            outbox.setString(4, orderId);
            outbox.setLong(5, version);
            outbox.setObject(6, commandId);
            outbox.setString(7, correlation);
            outbox.setObject(8, at);
            outbox.setString(9, event.path("payload").toString());
            outbox.setString(10, event.path("payloadHash").asText());
            outbox.setString(11, event.toString());
            outbox.setString(12, "order." + status.toLowerCase(java.util.Locale.ROOT) + ".v1");
            outbox.setObject(13, at);
            outbox.executeUpdate();
            db.commit();
        } finally {
            db.rollback();
            db.setAutoCommit(true);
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
        return factory(RABBIT, user, password);
    }

    private static ConnectionFactory factory(GenericContainer<?> broker, String user, String password) {
        var factory = new ConnectionFactory();
        factory.setHost(broker.getHost());
        factory.setPort(broker.getMappedPort(5672));
        factory.setUsername(user);
        factory.setPassword(password);
        factory.setAutomaticRecoveryEnabled(false);
        return factory;
    }
}
