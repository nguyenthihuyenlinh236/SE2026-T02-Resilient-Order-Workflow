package com.example.orderworkflow.order.messaging;

import java.time.Duration;

import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory.ConfirmType;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "order.outbox.publisher.enabled", havingValue = "true")
class OutboxPublisherConfiguration {
    @Bean
    OutboxPublisher outboxPublisher(OutboxPublisherRepository repository, RabbitTemplate rabbit, JdbcTemplate jdbc,
            MeterRegistry meters, RabbitProperties properties,
            @Value("${RABBITMQ_PUBLISHER_USERNAME:order-outbox-publisher}") String publisher,
            @Value("${RABBITMQ_ADMIN_USERNAME:workflow-admin}") String administrator,
            @Value("${order.outbox.publisher.confirm-timeout}") Duration timeout,
            @Value("${order.outbox.publisher.lease}") Duration lease) {
        if (publisher.isBlank() || !publisher.equals(properties.determineUsername())
                || publisher.equals(administrator) || properties.determinePassword() == null
                || properties.determinePassword().isBlank()
                || properties.getPublisherConfirmType() != ConfirmType.CORRELATED
                || !properties.isPublisherReturns() || !Boolean.TRUE.equals(properties.getTemplate().getMandatory())) {
            throw new IllegalStateException("Outbox requires dedicated publisher credentials, correlated confirms and returns");
        }
        if (timeout.toMillis() < 1 || lease.compareTo(timeout) <= 0) {
            throw new IllegalArgumentException("Outbox lease must exceed a positive confirm timeout");
        }
        return new OutboxPublisher(repository, new RabbitOutboxTransport(rabbit, timeout), lease, jdbc, meters);
    }
}
