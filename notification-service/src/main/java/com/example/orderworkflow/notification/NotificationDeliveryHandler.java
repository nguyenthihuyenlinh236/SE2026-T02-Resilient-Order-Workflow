package com.example.orderworkflow.notification;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Delivery;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class NotificationDeliveryHandler {
    public static final String CONSUMER_NAME = "notification.order-events.v1";
    public enum Outcome { ACK_NEW, ACK_DUPLICATE, QUARANTINE_REQUIRED }
    record Conflict(NotificationEventValidator.Event observed, InboxRepository.Hashes original) {
    }

    public record Result(Outcome outcome, String reason, Conflict conflict) {
    }

    private final NotificationEventValidator validator;
    private final NotificationIntakeService intake;

    public NotificationDeliveryHandler(NotificationEventValidator validator, NotificationIntakeService intake) {
        this.validator = validator;
        this.intake = intake;
    }

    /**
     * Adapter for one delivery. The caller owns the channel lifecycle and must stop intake
     * on rejection or failure until recovery can safely act on the unacked delivery.
     */
    public Result handle(Channel channel, Delivery delivery, OffsetDateTime receivedAt, OffsetDateTime retainUntil,
                         Function<NotificationEventValidator.Event, List<TaskRepository.PlannedTask>> planner)
            throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Delivery must own its commit boundary");
        }
        Objects.requireNonNull(receivedAt, "receivedAt");
        if (retainUntil == null || !retainUntil.isAfter(receivedAt)) {
            throw new IllegalArgumentException("A valid retention policy must supply the deadline");
        }
        NotificationEventValidator.Event event;
        try {
            event = validator.validate(delivery);
        } catch (NotificationEventValidator.Rejected rejected) {
            return new Result(Outcome.QUARANTINE_REQUIRED, rejected.failure().name(), null);
        }
        List<TaskRepository.PlannedTask> plan = List.copyOf(planner.apply(event));
        var disposition = plan.isEmpty() ? InboxRepository.Disposition.IGNORED : InboxRepository.Disposition.ACCEPTED;
        var entry = new InboxRepository.Entry(UUID.randomUUID(), CONSUMER_NAME, event.eventId(),
                event.eventType(), event.schemaVersion(), event.payloadHash(), event.envelopeHash(), null,
                receivedAt, OffsetDateTime.now(java.time.ZoneOffset.UTC), retainUntil, disposition);
        var result = intake.persistWithEvidence(entry, plan);
        if (result.result() == InboxRepository.Result.CONFLICT) {
            return new Result(Outcome.QUARANTINE_REQUIRED, "IDENTITY_CONFLICT", new Conflict(event, result.originalConflictHashes()));
        }
        channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
        return new Result(result.result() == InboxRepository.Result.NEW ? Outcome.ACK_NEW : Outcome.ACK_DUPLICATE, null, null);
    }
}
