package com.example.orderworkflow.order.messaging;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import com.example.orderworkflow.order.repository.OutboxPublisherRepository;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.OutboxClaim;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.PublishResult;
import com.example.orderworkflow.order.repository.OutboxPublisherRepository.RetryPolicy;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public class OutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final RetryPolicy RETRY = RetryPolicy.defaults();

    enum Outcome { ACK, BROKER_RETURN, BROKER_NACK, BROKER_TIMEOUT, BROKER_CONNECTION_FAILURE,
        ROUTING_MISMATCH, INTERRUPTED }

    @FunctionalInterface
    interface Transport {
        Outcome publish(OutboxClaim claim);
    }

    private final OutboxPublisherRepository repository;
    private final Transport transport;
    private final Duration lease;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final AtomicLong backlog = new AtomicLong();
    private final AtomicLong oldestSeconds = new AtomicLong();

    OutboxPublisher(OutboxPublisherRepository repository, Transport transport, Duration lease, JdbcTemplate jdbc,
                    MeterRegistry meters) {
        this.repository = repository;
        this.transport = transport;
        this.lease = lease;
        this.jdbc = jdbc;
        this.meters = meters;
        meters.gauge("order.outbox.pending", backlog);
        meters.gauge("order.outbox.oldest.seconds", oldestSeconds);
    }

    @Scheduled(fixedDelayString = "${order.outbox.publisher.poll-interval}")
    public void publishDue() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox publishing requires a committed claim");
        }
        // Claim one at a time so entries do not wait locally while their lease is running.
        var claims = repository.claimDueBatch(1, lease, RETRY);
        for (OutboxClaim claim : claims) {
            publish(claim);
        }
        jdbc.query("""
                SELECT count(*), COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - min(created_at))), 0)::bigint
                FROM outbox_events WHERE publish_status = 'NEW'
                  AND aggregate_version IS NOT NULL AND envelope IS NOT NULL
                """, row -> {
            backlog.set(row.getLong(1));
            oldestSeconds.set(Math.max(0, row.getLong(2)));
        });
    }

    private void publish(OutboxClaim claim) {
        String expectedRouting = switch (claim.eventType()) {
            case "OrderConfirmed" -> "order.confirmed.v1";
            case "OrderFailed" -> "order.failed.v1";
            case "OrderExpired" -> "order.expired.v1";
            default -> "";
        };
        boolean routingMatched = !expectedRouting.isEmpty() && expectedRouting.equals(claim.routingKey())
                && "row.events.v1".equals(claim.exchangeName());
        Outcome outcome = routingMatched ? transport.publish(claim) : Outcome.ROUTING_MISMATCH;
        meters.counter("order.outbox.publish.attempts", "outcome", outcome.name()).increment();
        boolean updated = outcome == Outcome.ACK
                ? repository.markPublished(claim, new PublishResult(true, false, true))
                : repository.recordFailure(claim, outcome.name(), RETRY);
        if (!updated) {
            meters.counter("order.outbox.publish.stale").increment();
        } else if (outcome != Outcome.ACK) {
            meters.counter("order.outbox.publish.retry").increment();
        }
        LOG.debug("Outbox event={} attempt={} outcome={} authority={}", claim.eventId(),
                claim.attemptCount(), outcome, updated);
        if (updated && outcome != Outcome.ACK && claim.attemptCount() == 8) {
            LOG.warn("Outbox event={} entered background retry outcome={}", claim.eventId(), outcome);
        }
    }
}
