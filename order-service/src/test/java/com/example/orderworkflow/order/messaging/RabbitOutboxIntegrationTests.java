package com.example.orderworkflow.order.messaging;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository.EventData;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.OutboxClaim;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.PublishResult;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.RetryPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest(properties = {"spring.sql.init.mode=never", "management.health.rabbit.enabled=false",
        "order.outbox.publisher.enabled=true",
        "order.outbox.publisher.backoff=3s,4s,5s,6s,7s,8s,9s",
        "order.outbox.publisher.background-interval=17s"})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class RabbitOutboxIntegrationTests {
    private static final String EXCHANGE = "row.events.v1";
    private static final String QUEUE = "row.notification.order-events.v1";
    private static final String ADMIN = "test-broker-admin";
    private static final String PUBLISHER = "order-outbox-publisher";
    private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
    private static final String PUBLISHER_PASSWORD = UUID.randomUUID().toString();
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>(
            "rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173")
            .withNetwork(NETWORK).withNetworkAliases("rabbitmq")
            .withExposedPorts(5672, 15672)
            .withEnv("RABBITMQ_DEFAULT_USER", ADMIN).withEnv("RABBITMQ_DEFAULT_PASS", ADMIN_PASSWORD)
            .waitingFor(Wait.forHttp("/api/overview").forPort(15672)
                    .withBasicCredentials(ADMIN, ADMIN_PASSWORD));

    @Container
    static final GenericContainer<?> TOPOLOGY = new GenericContainer<>(
            "python:3.13-alpine@sha256:2d9aefe2fef018a7eb2c13064c89c71929800fd2e5dccdbf52ea5da5bb8d929a")
            .dependsOn(RABBIT).withNetwork(NETWORK)
            .withCopyFileToContainer(MountableFile.forHostPath("../infra/rabbitmq/topology.py"), "/app/topology.py")
            .withEnv("RABBITMQ_ADMIN_USERNAME", ADMIN).withEnv("RABBITMQ_ADMIN_PASSWORD", ADMIN_PASSWORD)
            .withEnv("RABBITMQ_PUBLISHER_PASSWORD", PUBLISHER_PASSWORD)
            .withEnv("RABBITMQ_CONSUMER_PASSWORD", UUID.randomUUID().toString())
            .withEnv("RABBITMQ_QUEUE_MAX_LENGTH_BYTES", "4096")
            .withCommand("sh", "-ec", "python /app/topology.py provision && python /app/topology.py check && sleep infinity")
            .waitingFor(Wait.forLogMessage(".*RabbitMQ topology and service permissions are ready.*\\n", 1));

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        p.add("spring.datasource.username", POSTGRES::getUsername);
        p.add("spring.datasource.password", POSTGRES::getPassword);
        p.add("spring.rabbitmq.host", RABBIT::getHost);
        p.add("spring.rabbitmq.port", RABBIT::getFirstMappedPort);
        p.add("spring.rabbitmq.username", () -> PUBLISHER);
        p.add("spring.rabbitmq.password", () -> PUBLISHER_PASSWORD);
        p.add("spring.rabbitmq.connection-timeout", () -> "2s");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OrderStateRepository writer;
    @Autowired OutboxPublisherRepository repository;
    @Autowired RabbitTemplate rabbit;
    @Autowired CachingConnectionFactory connections;
    @Autowired ObjectMapper json;
    @Autowired OutboxPublisher runtimePublisher;
    @Autowired RetryPolicy runtimeRetry;

    // The production bean is invoked explicitly so timer ticks do not race with DB fixtures.
    @MockitoBean TaskScheduler taskScheduler;

    @BeforeEach
    void reset() throws Exception {
        jdbc.execute("TRUNCATE closure_evidence_bindings, closure_gate_bindings, closure_dispatch_sends, closure_dispatch_bindings, order_payment_attempt_requests, saga_audit,saga_obligations,verified_evidence,gate_invocations,"
                + "saga_attempts,saga_steps,saga_intents,payment_attempts,payment_obligations,"
                + "sagas,outbox_events,order_items,order_idempotency,idempotency_records,orders,users,product_catalog");
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            channel.queuePurge(QUEUE);
        }
    }

    @Test
    void threeReviewedEnvelopesReachTheRealBrokerUnchanged() throws Exception {
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            for (String status : new String[] {"confirmed", "failed", "expired"}) {
                OutboxClaim fixture = fixture(status);
                assertThat(transport().publish(fixture)).isEqualTo(OutboxPublisher.Outcome.ACK);
                assertMessage(receive(channel), fixture);
            }
        }
    }

    @Test
    void validDatabaseEventIsPublishedAndTerminalOrderRemainsUnchanged() throws Exception {
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            for (String status : new String[] {"confirmed", "failed", "expired"}) {
                OutboxClaim event = seed(status);
                publisher(claim -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    assertThat(row(claim.eventId(), "claim_token", UUID.class)).isEqualTo(claim.claimToken());
                    return transport().publish(claim);
                }).publishDue();
                assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("PUBLISHED");
                assertTerminalAndOneEvent(event);
                assertMessage(receive(channel), event);
            }
        }
    }

    @Test
    void mandatoryReturnWithAckKeepsOutboxPendingAndRetryPersisted() throws Exception {
        OutboxClaim event = seed();
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            channel.queueUnbind(QUEUE, EXCHANGE, event.routingKey());
            try {
                publisher(transport()).publishDue();
                assertPending(event, "BROKER_RETURN", 1);
                assertThat(channel.basicGet(QUEUE, true)).isNull();
            } finally {
                channel.queueBind(QUEUE, EXCHANGE, event.routingKey());
            }
        }
        assertTerminalAndOneEvent(event);
    }

    @Test
    void realQueueCapacityNackKeepsOutboxPending() throws Exception {
        OutboxClaim event = seed();
        // Fill only this test broker's quorum queue. The pinned topology uses reject-publish.
        OutboxPublisher.Outcome outcome = OutboxPublisher.Outcome.ACK;
        for (int i = 0; i < 48 && outcome == OutboxPublisher.Outcome.ACK; i++) {
            OutboxClaim attempt = new OutboxClaim(event.eventId(), event.eventType(), event.orderId(),
                    event.aggregateVersion(), event.commandId(), event.correlationId(), event.occurredAt(),
                    event.payloadJson(), event.payloadHash(), event.envelopeJson(), event.exchangeName(),
                    event.routingKey(), UUID.randomUUID(), event.leaseUntil(), i + 1);
            outcome = transport().publish(attempt);
        }
        assertThat(outcome).isEqualTo(OutboxPublisher.Outcome.BROKER_NACK);
        publisher(transport()).publishDue();
        assertPending(event, "BROKER_NACK", 1);
    }

    @Test
    void confirmTimeoutDoesNotPublishEvenIfLateConfirmArrives() throws Exception {
        OutboxClaim event = seed();
        RabbitTemplate stalled = org.mockito.Mockito.mock(RabbitTemplate.class);
        var timeout = new RabbitOutboxTransport(stalled, Duration.ofMillis(10));
        // Fault injection: the Spring confirm future stays incomplete until after the timeout.
        publisher(timeout).publishDue();
        var callback = org.mockito.ArgumentCaptor.forClass(org.springframework.amqp.rabbit.connection.CorrelationData.class);
        org.mockito.Mockito.verify(stalled).send(org.mockito.ArgumentMatchers.eq(EXCHANGE),
                org.mockito.ArgumentMatchers.eq(event.routingKey()),
                org.mockito.ArgumentMatchers.any(org.springframework.amqp.core.Message.class), callback.capture());
        callback.getValue().getFuture().complete(
                new org.springframework.amqp.rabbit.connection.CorrelationData.Confirm(true, null));
        assertPending(event, "BROKER_TIMEOUT", 1);
    }

    @Test
    void brokerOutageAndRestartRecoverSameEvent() throws Exception {
        OutboxClaim event = seed();
        rabbitControl("stop_app");
        try {
            connections.resetConnection();
            publisher(transport()).publishDue();
            assertPending(event, "BROKER_CONNECTION_FAILURE", 1);
        } finally {
            rabbitControl("start_app");
            var readiness = TOPOLOGY.execInContainer("python", "/app/topology.py", "check");
            assertThat(readiness.getExitCode()).as(readiness.getStderr()).isZero();
            connections.resetConnection();
        }
        due(event.eventId());
        publisher(transport()).publishDue();
        assertThat(row(event.eventId(), "attempt_count", Integer.class)).isEqualTo(2);
        assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("PUBLISHED");
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            assertMessage(receive(channel), event);
        }
        assertTerminalAndOneEvent(event);
    }

    @Test
    void workerCrashAfterBrokerAckReplaysAndOldFenceCannotOverwrite() throws Exception {
        OutboxClaim event = seed();
        OutboxClaim old = repository.claimDueBatch(1, LEASE).get(0);
        assertThat(transport().publish(old)).isEqualTo(OutboxPublisher.Outcome.ACK);
        assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("NEW");
        expireAndMakeDue(event.eventId());
        publisher(claim -> {
            assertThat(claim.claimToken()).isNotEqualTo(old.claimToken());
            assertThat(repository.markPublished(old, new PublishResult(true, false, true))).isFalse();
            assertThat(repository.recordFailure(old, "STALE_RESULT", RetryPolicy.defaults())).isFalse();
            return transport().publish(claim);
        }).publishDue();
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            assertMessage(receive(channel), event);
            assertMessage(receive(channel), event);
        }
        assertThat(row(event.eventId(), "attempt_count", Integer.class)).isEqualTo(2);
        assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("PUBLISHED");
        assertTerminalAndOneEvent(event);
    }

    @Test
    void crashBeforeRecordingReturnedPublishKeepsAlreadyPersistedRetry() throws Exception {
        OutboxClaim event = seed();
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            channel.queueUnbind(QUEUE, EXCHANGE, event.routingKey());
            try {
                OutboxClaim old = repository.claimDueBatch(1, LEASE).get(0);
                Timestamp scheduled = row(event.eventId(), "next_attempt_at", Timestamp.class);
                assertThat(transport().publish(old)).isEqualTo(OutboxPublisher.Outcome.BROKER_RETURN);
                // Simulate a process stopping before it calls recordFailure.
                assertThat(row(event.eventId(), "next_attempt_at", Timestamp.class)).isEqualTo(scheduled);
                assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("NEW");
            } finally {
                channel.queueBind(QUEUE, EXCHANGE, event.routingKey());
            }
            expireAndMakeDue(event.eventId());
            publisher(transport()).publishDue();
            assertMessage(receive(channel), event);
            assertThat(row(event.eventId(), "attempt_count", Integer.class)).isEqualTo(2);
            assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("PUBLISHED");
        }
    }

    @Test
    void abandonedClaimReservesRetryScheduleBeforeAnyNetworkIo() throws Exception {
        OutboxClaim event = seed();
        jdbc.update("UPDATE outbox_events SET attempt_count = 7 WHERE event_id = ?", event.eventId());
        OutboxClaim abandoned = repository.claimDueBatch(1, LEASE).get(0);
        assertThat(abandoned.attemptCount()).isEqualTo(8);
        Timestamp next = row(event.eventId(), "next_attempt_at", Timestamp.class);
        jdbc.update("UPDATE outbox_events SET lease_until = clock_timestamp() WHERE event_id = ?", event.eventId());
        publisher(claim -> { throw new AssertionError("Not due"); }).publishDue();
        assertThat(row(event.eventId(), "next_attempt_at", Timestamp.class)).isEqualTo(next);
        assertThat(row(event.eventId(), "attempt_count", Integer.class)).isEqualTo(8);
        due(event.eventId());
        publisher(claim -> OutboxPublisher.Outcome.BROKER_CONNECTION_FAILURE).publishDue();
        assertPending(event, "BROKER_CONNECTION_FAILURE", 9);
        assertThat(Duration.between(Instant.now(), row(event.eventId(), "next_attempt_at", Timestamp.class).toInstant()))
                .isBetween(Duration.ofSeconds(54), Duration.ofSeconds(61));
    }

    @Test
    void runtimeWiringHonorsReturnAndConfiguredRetryThenPublishesWithDedicatedIdentity() throws Exception {
        OutboxClaim event = seed();
        assertThat(connections.getRabbitConnectionFactory().getUsername()).isEqualTo(PUBLISHER);
        assertThat(connections.isPublisherReturns()).isTrue();
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            channel.queueUnbind(QUEUE, EXCHANGE, event.routingKey());
            Instant before = Instant.now();
            try {
                runtimePublisher.publishDue();
                assertPending(event, "BROKER_RETURN", 1);
                Instant next = row(event.eventId(), "next_attempt_at", Timestamp.class).toInstant();
                assertThat(next).isBetween(before.plusSeconds(3), Instant.now().plusSeconds(3));
            } finally {
                channel.queueBind(QUEUE, EXCHANGE, event.routingKey());
            }
            due(event.eventId());
            runtimePublisher.publishDue();
            assertMessage(receive(channel), event);
            assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("PUBLISHED");
        }
    }

    @Test
    void runtimeWarnsOnceOnFirstBackgroundClaimEvenAfterAttemptEightCrash(CapturedOutput output) throws Exception {
        OutboxClaim event = seed();
        jdbc.update("UPDATE outbox_events SET attempt_count = 7 WHERE event_id = ?", event.eventId());
        Instant before = Instant.now();
        OutboxClaim interrupted = repository.claimDueBatch(1, LEASE, runtimeRetry).get(0);
        assertThat(interrupted.attemptCount()).isEqualTo(8);
        Instant next = row(event.eventId(), "next_attempt_at", Timestamp.class).toInstant();
        assertThat(next).isBetween(before.plusSeconds(17), Instant.now().plusSeconds(17));

        // Simulate a crash before recording the broker outcome of attempt 8.
        expireAndMakeDue(event.eventId());
        try (Connection connection = admin(); Channel channel = connection.createChannel()) {
            channel.queueUnbind(QUEUE, EXCHANGE, event.routingKey());
            try {
                runtimePublisher.publishDue();
                assertPending(event, "BROKER_RETURN", 9);
                due(event.eventId());
                runtimePublisher.publishDue();
                assertPending(event, "BROKER_RETURN", 10);

                OutboxClaim normal = seed("failed");
                jdbc.update("UPDATE outbox_events SET attempt_count = 7 WHERE event_id = ?", normal.eventId());
                channel.queueUnbind(QUEUE, EXCHANGE, normal.routingKey());
                try {
                    runtimePublisher.publishDue();
                    assertPending(normal, "BROKER_RETURN", 8);
                    due(normal.eventId());
                    runtimePublisher.publishDue();
                    assertPending(normal, "BROKER_RETURN", 9);
                } finally {
                    channel.queueBind(QUEUE, EXCHANGE, normal.routingKey());
                }
                assertThat(output.getOut()).containsOnlyOnce(event.eventId() + " entered background retry")
                        .containsOnlyOnce(normal.eventId() + " entered background retry");
            } finally {
                channel.queueBind(QUEUE, EXCHANGE, event.routingKey());
            }
        }
    }

    private OutboxPublisher publisher(OutboxPublisher.Transport transport) {
        return new OutboxPublisher(repository, transport, LEASE, jdbc, new SimpleMeterRegistry(), RetryPolicy.defaults());
    }

    private RabbitOutboxTransport transport() {
        return new RabbitOutboxTransport(rabbit, Duration.ofSeconds(5));
    }

    private OutboxClaim fixture(String status) throws Exception {
        String body = new ClassPathResource("issue63/order-" + status + ".json").getContentAsString(UTF_8);
        JsonNode env = json.readTree(body);
        var sorted = new TreeMap<String, String>();
        env.path("payload").fields().forEachRemaining(field -> sorted.put(field.getKey(), field.getValue().asText()));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(sorted)));
        assertThat(hash).isEqualTo(env.path("payloadHash").asText());
        return new OutboxClaim(UUID.fromString(env.path("eventId").asText()), env.path("eventType").asText(),
                env.path("aggregateId").asText(), env.path("aggregateVersion").asLong(), null,
                env.path("correlationId").asText(), Instant.parse(env.path("occurredAt").asText()),
                env.path("payload").toString(), hash, body, EXCHANGE, "order." + status + ".v1",
                UUID.randomUUID(), Instant.now().plus(LEASE), 1);
    }

    private OutboxClaim seed() throws Exception {
        return seed("confirmed");
    }

    private OutboxClaim seed(String fixtureStatus) throws Exception {
        OutboxClaim sample = fixture(fixtureStatus);
        String status = fixtureStatus.toUpperCase(java.util.Locale.ROOT);
        // The public fixture command ID is a string. A persisted Outbox command column is UUID.
        // Keep the public fixture unchanged and use the existing writer with a separate valid DB event.
        UUID command = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        ObjectNode envelope = (ObjectNode) json.readTree(sample.envelopeJson());
        envelope.put("commandId", command.toString());
        envelope.put("eventId", eventId.toString());
        Instant at = sample.occurredAt();
        jdbc.update("""
                INSERT INTO orders(order_id, customer_id, client_id, store_id, status, total_amount, currency,
                    reservation_id, correlation_id, created_at, updated_at, expire_at, version,
                    confirmed_at, failed_at, expired_at, terminal_at)
                VALUES (?, 'fixture-buyer', 'fixture-client', 'fixture-store', ?, 1, 'VND',
                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, sample.orderId(), status, "fixture-reservation-" + sample.orderId(), sample.correlationId(),
                Timestamp.from(at.minusSeconds(60)), Timestamp.from(at),
                Timestamp.from(at.plusSeconds(status.equals("EXPIRED") ? -1 : 60)), sample.aggregateVersion(),
                status.equals("CONFIRMED") ? Timestamp.from(at) : null,
                status.equals("FAILED") ? Timestamp.from(at) : null,
                status.equals("EXPIRED") ? Timestamp.from(at) : null, Timestamp.from(at));
        writer.insertOutbox(eventId, sample.eventType(), sample.orderId(),
                new EventData(sample.correlationId(), null, at, command, sample.aggregateVersion()),
                sample.routingKey(), sample.payloadJson(), sample.payloadHash(), envelope.toString());
        String stored = row(eventId, "envelope::text", String.class);
        return new OutboxClaim(eventId, sample.eventType(), sample.orderId(), sample.aggregateVersion(), command,
                sample.correlationId(), at, sample.payloadJson(), sample.payloadHash(), stored, EXCHANGE,
                sample.routingKey(), UUID.randomUUID(), Instant.now().plus(LEASE), 1);
    }

    private void assertMessage(GetResponse message, OutboxClaim event) throws Exception {
        assertThat(message.getEnvelope().getExchange()).isEqualTo(event.exchangeName());
        assertThat(message.getEnvelope().getRoutingKey()).isEqualTo(event.routingKey());
        assertThat(message.getProps().getMessageId()).isEqualTo(event.eventId().toString());
        assertThat(message.getProps().getCorrelationId()).isEqualTo(event.correlationId());
        assertThat(message.getProps().getType()).isEqualTo(event.eventType());
        assertThat(message.getProps().getContentType()).isEqualTo("application/json");
        assertThat(message.getProps().getContentEncoding()).isEqualTo("UTF-8");
        assertThat(message.getProps().getDeliveryMode()).isEqualTo(2);
        assertThat(new String(message.getBody(), UTF_8)).isEqualTo(event.envelopeJson());
        assertThat(json.readTree(message.getBody()).path("payloadHash").asText()).isEqualTo(event.payloadHash());
    }

    private GetResponse receive(Channel channel) throws Exception {
        for (int i = 0; i < 50; i++) {
            GetResponse result = channel.basicGet(QUEUE, true);
            if (result != null) {
                return result;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("No message routed to test quorum queue");
    }

    private void assertPending(OutboxClaim event, String error, int attempt) {
        assertThat(row(event.eventId(), "last_error", String.class)).isEqualTo(error);
        assertThat(row(event.eventId(), "publish_status", String.class)).isEqualTo("NEW");
        assertThat(row(event.eventId(), "attempt_count", Integer.class)).isEqualTo(attempt);
        assertThat(row(event.eventId(), "next_attempt_at", Timestamp.class).toInstant()).isAfter(Instant.now());
        assertThat(row(event.eventId(), "envelope::text", String.class)).isEqualTo(event.envelopeJson());
        assertThat(row(event.eventId(), "payload_hash", String.class)).isEqualTo(event.payloadHash());
    }

    private void assertTerminalAndOneEvent(OutboxClaim event) {
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE order_id = ?", String.class, event.orderId()))
                .isEqualTo(event.routingKey().split("\\.")[1].toUpperCase(java.util.Locale.ROOT));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE order_id = ?", Long.class, event.orderId()))
                .isEqualTo(1);
    }

    private <T> T row(UUID eventId, String column, Class<T> type) {
        return jdbc.queryForObject("SELECT " + column + " FROM outbox_events WHERE event_id = ?", type, eventId);
    }

    private void due(UUID eventId) {
        jdbc.update("UPDATE outbox_events SET next_attempt_at = clock_timestamp() WHERE event_id = ?", eventId);
    }

    private void expireAndMakeDue(UUID eventId) {
        jdbc.update("""
                UPDATE outbox_events SET lease_until = clock_timestamp(), next_attempt_at = clock_timestamp()
                WHERE event_id = ?
                """, eventId);
    }

    private Connection admin() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(5672));
        factory.setUsername(ADMIN);
        factory.setPassword(ADMIN_PASSWORD);
        return factory.newConnection();
    }

    private void rabbitControl(String verb) throws Exception {
        var result = RABBIT.execInContainer("rabbitmqctl", verb);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }
}
