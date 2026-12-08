package com.example.orderworkflow.order.messaging;

import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory.ConfirmType;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(OutboxPublisherProperties.class)
@ConditionalOnProperty(name = "order.outbox.publisher.enabled", havingValue = "true")
class OutboxPublisherConfiguration {
    @Bean
    OutboxPublisherRepository.RetryPolicy outboxRetryPolicy(OutboxPublisherProperties config) {
        return new OutboxPublisherRepository.RetryPolicy(config.backoff(), config.backgroundInterval());
    }

    @Bean
    OutboxPublisher outboxPublisher(OutboxPublisherRepository repository, RabbitTemplate rabbit, JdbcTemplate jdbc,
            MeterRegistry meters, RabbitProperties properties,
            @Value("${RABBITMQ_PUBLISHER_USERNAME:order-outbox-publisher}") String publisher,
            @Value("${RABBITMQ_ADMIN_USERNAME:workflow-admin}") String administrator,
            OutboxPublisherProperties config, OutboxPublisherRepository.RetryPolicy retry) {
        if (publisher.isBlank() || !publisher.equals(properties.determineUsername())
                || publisher.equals(administrator) || properties.determinePassword() == null
                || properties.determinePassword().isBlank()
                || properties.getPublisherConfirmType() != ConfirmType.CORRELATED
                || !properties.isPublisherReturns() || !Boolean.TRUE.equals(properties.getTemplate().getMandatory())) {
            throw new IllegalStateException("Outbox requires dedicated publisher credentials, correlated confirms and returns");
        }
        if (config.confirmTimeout().toMillis() < 1 || config.lease().compareTo(config.confirmTimeout()) <= 0) {
            throw new IllegalArgumentException("Outbox lease must exceed a positive confirm timeout");
        }
        return new OutboxPublisher(repository, new RabbitOutboxTransport(rabbit, config.confirmTimeout()),
                config.lease(), jdbc, meters, retry);
    }
}
