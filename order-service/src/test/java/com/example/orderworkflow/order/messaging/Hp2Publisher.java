package com.example.orderworkflow.order.messaging;

import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import static org.assertj.core.api.Assertions.assertThat;

/** Run one production poll with a real transaction proxy, no competing scheduler. */
public final class Hp2Publisher {
    @EnableTransactionManagement
    static class Transactions {}

    public static void publish(JdbcTemplate db, int port, String password, Map<String, Object> trace) throws Exception {
        var properties = new RabbitProperties();
        properties.setHost("127.0.0.1");
        properties.setPort(port);
        properties.setUsername("order-outbox-publisher");
        properties.setPassword(password);
        properties.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        properties.setPublisherReturns(true);
        properties.getTemplate().setMandatory(true);
        var connection = new CachingConnectionFactory(properties.getHost(), properties.getPort());
        connection.setUsername(properties.getUsername());
        connection.setPassword(properties.getPassword());
        connection.setPublisherConfirmType(properties.getPublisherConfirmType());
        connection.setPublisherReturns(properties.isPublisherReturns());
        var meters = new SimpleMeterRegistry();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class, OutboxPublisherRepository.class);
            context.registerBean(JdbcTemplate.class, () -> db);
            context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(db.getDataSource()));
            context.refresh();
            var template = new RabbitTemplate(connection);
            template.setMandatory(properties.getTemplate().getMandatory());
            var correlation = new AtomicReference<CorrelationData>();
            template.addBeforePublishPostProcessors(new org.springframework.amqp.core.MessagePostProcessor() {
                public org.springframework.amqp.core.Message postProcessMessage(org.springframework.amqp.core.Message msg) {
                    throw new IllegalStateException("Missing correlation");
                }
                public org.springframework.amqp.core.Message postProcessMessage(org.springframework.amqp.core.Message msg,
                        org.springframework.amqp.core.Correlation data, String exchange, String routing) {
                    assertThat(correlation.compareAndSet(null, (CorrelationData) data)).isTrue();
                    var p = msg.getMessageProperties();
                    trace.put("publish_metadata", Map.of("message_id", p.getMessageId(), "type", p.getType(),
                            "correlation_id", p.getCorrelationId(), "exchange", exchange, "routing_key", routing,
                            "delivery_mode", org.springframework.amqp.core.MessageDeliveryMode.toInt(p.getDeliveryMode())));
                    try {
                        trace.put("published", new ObjectMapper().readTree(msg.getBody()));
                    } catch (java.io.IOException bad) {
                        throw new IllegalStateException(bad);
                    }
                    return msg;
                }
            });
            var config = new OutboxPublisherConfiguration();
            var settings = new OutboxPublisherProperties(Duration.ofSeconds(5), Duration.ofSeconds(30),
                    List.of(1, 2, 4, 8, 16, 32, 60).stream().map(Duration::ofSeconds).toList(), Duration.ofSeconds(60));
            config.outboxPublisher(context.getBean(OutboxPublisherRepository.class), template, db, meters,
                    properties, properties.getUsername(), "test-broker-admin", settings,
                    config.outboxRetryPolicy(settings)).publishDue();
            var confirm = correlation.get().getFuture().get(5, TimeUnit.SECONDS);
            assertThat(confirm.isAck()).isTrue();
            assertThat(correlation.get().getReturned()).isNull();
            assertThat(meters.get("order.outbox.publish.attempts").tag("outcome", "ACK").counter().count()).isOne();
            trace.put("confirm_ack", confirm.isAck());
            trace.put("returned", correlation.get().getReturned() != null);
        } finally {
            meters.close();
            connection.destroy();
        }
    }
}
