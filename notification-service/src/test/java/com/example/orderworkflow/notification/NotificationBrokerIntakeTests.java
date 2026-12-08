package com.example.orderworkflow.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@Testcontainers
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

    @Autowired NotificationDeliveryHandler handler;
    @Autowired JdbcClient jdbc;

    @Test
    void realBrokerAcceptsThreeTerminalsAndDedupeButKeepsConflictUnacked() throws Exception {
        try (Connection publisher = connect("order-outbox-publisher", PUBLISHER_PASSWORD);
             Connection consumer = connect(NotificationDeliveryHandler.CONSUMER_NAME, CONSUMER_PASSWORD);
             Channel output = publisher.createChannel()) {
            output.confirmSelect();
            try (Channel input = consumer.createChannel()) {
                for (String name : List.of("order-confirmed.json", "order-failed.json", "order-expired.json")) {
                    publish(output, NotificationEventValidatorTests.fixture(name));
                    assertThat(handle(input, receive(input)).outcome()).isEqualTo(NotificationDeliveryHandler.Outcome.ACK_NEW);
                }
                publish(output, NotificationEventValidatorTests.fixture("order-confirmed.json"));
                assertThat(handle(input, receive(input)).outcome()).isEqualTo(NotificationDeliveryHandler.Outcome.ACK_DUPLICATE);
                assertThat(jdbc.sql("SELECT count(*) FROM notification.inbox_messages").query(Long.class).single()).isEqualTo(3);
                assertThat(jdbc.sql("SELECT count(*) FROM notification.notification_tasks").query(Long.class).single()).isEqualTo(3);

                publish(output, NotificationEventValidatorTests.fixture("order-confirmed-envelope-conflict.json"));
                assertThat(handle(input, receive(input)).outcome())
                        .isEqualTo(NotificationDeliveryHandler.Outcome.QUARANTINE_REQUIRED);
            }
            // Closing the test channel forces broker redelivery of the unacked conflict.
            try (Channel next = consumer.createChannel()) {
                assertThat(receive(next).getEnvelope().isRedeliver()).isTrue();
                assertThat(next.basicGet(QUEUE, false)).isNull();
            }
        }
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
        var factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(5672));
        factory.setUsername(user);
        factory.setPassword(password);
        return factory.newConnection();
    }
}
