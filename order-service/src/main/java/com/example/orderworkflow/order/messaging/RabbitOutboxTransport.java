package com.example.orderworkflow.order.messaging;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.example.orderworkflow.order.repository.OutboxPublisherRepository.OutboxClaim;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

final class RabbitOutboxTransport implements OutboxPublisher.Transport {
    private final RabbitTemplate rabbit;
    private final Duration timeout;

    RabbitOutboxTransport(RabbitTemplate rabbit, Duration timeout) {
        this.rabbit = rabbit;
        this.timeout = timeout;
    }

    @Override
    public OutboxPublisher.Outcome publish(OutboxClaim claim) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(claim.eventId().toString());
        properties.setCorrelationId(claim.correlationId());
        properties.setType(claim.eventType());
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        Message message = new Message(claim.envelopeJson().getBytes(UTF_8), properties);
        CorrelationData correlation = new CorrelationData(claim.eventId() + ":" + claim.claimToken());
        try {
            rabbit.send(claim.exchangeName(), claim.routingKey(), message, correlation);
            var confirm = correlation.getFuture().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            // Spring AMQP populates the correlated return before completing the confirm future.
            if (correlation.getReturned() != null) {
                return OutboxPublisher.Outcome.BROKER_RETURN;
            }
            return confirm.isAck() ? OutboxPublisher.Outcome.ACK : OutboxPublisher.Outcome.BROKER_NACK;
        } catch (TimeoutException timeoutError) {
            return OutboxPublisher.Outcome.BROKER_TIMEOUT;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return OutboxPublisher.Outcome.INTERRUPTED;
        } catch (AmqpException | ExecutionException failure) {
            return OutboxPublisher.Outcome.BROKER_CONNECTION_FAILURE;
        }
    }
}
