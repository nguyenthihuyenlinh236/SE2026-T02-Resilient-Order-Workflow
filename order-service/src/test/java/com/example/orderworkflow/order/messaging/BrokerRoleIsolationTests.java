package com.example.orderworkflow.order.messaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/** Real broker ACLs provisioned by the repository topology, isolated from application queues. */
class BrokerRoleIsolationTests {
    private static final String QUEUE = "row.notification.order-events.v1";
    private static final String EXCHANGE = "row.events.v1";
    private static final String ROUTE = "order.confirmed.v1";

    @Test
    void publisherCannotReadAndConsumerCannotWriteOrReconfigure() throws Exception {
        String admin = UUID.randomUUID().toString();
        String publisher = UUID.randomUUID().toString();
        String consumer = UUID.randomUUID().toString();
        try (var network = Network.newNetwork();
             var broker = new GenericContainer<>(
                     "rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173")
                     .withNetwork(network).withNetworkAliases("rabbitmq").withExposedPorts(5672, 15672)
                     .withEnv("RABBITMQ_DEFAULT_USER", "test-admin").withEnv("RABBITMQ_DEFAULT_PASS", admin)
                     .waitingFor(Wait.forHttp("/api/overview").forPort(15672).withBasicCredentials("test-admin", admin));
             var topology = new GenericContainer<>(
                     "python:3.13-alpine@sha256:2d9aefe2fef018a7eb2c13064c89c71929800fd2e5dccdbf52ea5da5bb8d929a")
                     .withNetwork(network)
                     .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/topology.py"), "/topology.py")
                     .withEnv("RABBITMQ_ADMIN_USERNAME", "test-admin").withEnv("RABBITMQ_ADMIN_PASSWORD", admin)
                     .withEnv("RABBITMQ_PUBLISHER_PASSWORD", publisher).withEnv("RABBITMQ_CONSUMER_PASSWORD", consumer)
                     .withEnv("RABBITMQ_QUEUE_MAX_LENGTH_BYTES", "4096")
                     .withCommand("sh", "-ec", "python /topology.py provision && python /topology.py check && sleep infinity")
                     .waitingFor(Wait.forLogMessage(".*RabbitMQ topology and service permissions are ready.*\\n", 1))) {
            broker.start();
            topology.start();
            try (var order = connect(broker, "order-outbox-publisher", publisher);
                 var notification = connect(broker, "notification.order-events.v1", consumer);
                 var writer = order.createChannel();
                 var reader = notification.createChannel()) {
                byte[] marker = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
                publish(writer, marker);
                denied(order, channel -> channel.basicGet(QUEUE, true));
                denied(notification, channel -> publish(channel, new byte[]{0}));
                for (var connection : new Connection[]{order, notification}) {
                    denied(connection, channel -> channel.queueDeclare("forbidden", false, false, true, null));
                }
                var received = reader.basicGet(QUEUE, false);
                assertTrue(received != null && Arrays.equals(marker, received.getBody()), "Original marker retained");
                reader.basicAck(received.getEnvelope().getDeliveryTag(), false);
                assertTrue(reader.basicGet(QUEUE, true) == null, "Denied publish left no extra marker");
            }
        }
    }

    private static Connection connect(GenericContainer<?> broker, String user, String password) throws Exception {
        var factory = new ConnectionFactory();
        factory.setHost(broker.getHost());
        factory.setPort(broker.getMappedPort(5672));
        factory.setUsername(user);
        factory.setPassword(password);
        factory.setAutomaticRecoveryEnabled(false);
        return factory.newConnection();
    }

    private static void publish(Channel channel, byte[] marker) throws Exception {
        channel.confirmSelect();
        channel.basicPublish(EXCHANGE, ROUTE, null, marker);
        channel.waitForConfirmsOrDie(5000);
    }

    @FunctionalInterface
    private interface Operation {
        void run(Channel channel) throws Exception;
    }

    private static void denied(Connection connection, Operation operation) throws Exception {
        Channel channel = connection.createChannel();
        try {
            operation.run(channel);
            fail("Broker accepted a forbidden operation");
        } catch (IOException | ShutdownSignalException failure) {
            var shutdown = channel.getCloseReason();
            assertTrue(shutdown != null && shutdown.getReason() instanceof AMQP.Channel.Close,
                    "Expected broker channel refusal");
            assertEquals(403, ((AMQP.Channel.Close) shutdown.getReason()).getReplyCode());
        } finally {
            if (channel.isOpen()) channel.abort();
        }
    }
}
