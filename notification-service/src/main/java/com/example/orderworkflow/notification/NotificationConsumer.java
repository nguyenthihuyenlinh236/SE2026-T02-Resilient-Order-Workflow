package com.example.orderworkflow.notification;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/** One owner processes deliveries and closes or restarts channels outside broker callbacks. */
class NotificationConsumer {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationConsumer.class);
    private static final String QUEUE = "row.notification.order-events.v1";
    private final ExecutorService owner = Executors.newSingleThreadExecutor();
    private final ConnectionFactory factory;
    private final NotificationDeliveryHandler handler;
    private final NotificationQuarantineService quarantine;
    private final int prefetch;
    private final int inlineLimit;
    private final Duration retention;
    private final List<String> channels;

    NotificationConsumer(ConnectionFactory factory, NotificationDeliveryHandler handler,
                         NotificationQuarantineService quarantine, int prefetch, int inlineLimit,
                         Duration retention, List<String> channels) {
        this.factory = factory;
        this.handler = handler;
        this.quarantine = quarantine;
        this.prefetch = prefetch;
        this.inlineLimit = inlineLimit;
        this.retention = retention;
        this.channels = List.copyOf(channels);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        owner.execute(this::run);
    }

    @PreDestroy
    void stop() {
        owner.shutdownNow();
    }

    private void run() {
        int delay = 1;
        while (!owner.isShutdown() && !Thread.currentThread().isInterrupted()) {
            try (var connection = factory.newConnection("notification-intake"); var channel = connection.createChannel()) {
                consume(channel);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception unavailable) {
                LOG.warn("Notification intake paused; retry in {} seconds ({})", delay,
                        unavailable.getClass().getSimpleName());
            }
            try {
                TimeUnit.SECONDS.sleep(delay);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
            delay = Math.min(delay * 2, 60);
        }
    }

    private void consume(Channel channel) throws Exception {
        var deliveries = new ArrayBlockingQueue<Delivery>(prefetch);
        var active = new AtomicBoolean(true);
        channel.basicQos(prefetch);
        channel.basicConsume(QUEUE, false, (tag, delivery) -> {
            if (!deliveries.offer(delivery)) {
                active.set(false);
            }
        }, tag -> active.set(false));

        while (active.get() && channel.isOpen() && !owner.isShutdown()) {
            Delivery delivery = deliveries.poll(1, TimeUnit.SECONDS);
            if (delivery == null) {
                continue;
            }
            if (delivery.getBody().length > inlineLimit) {
                LOG.warn("Notification intake paused: delivery exceeds inline limit; durable storage required");
                // Leave the delivery unacked. Restart after compatible storage/policy is available.
                while (!owner.isShutdown()) {
                    TimeUnit.SECONDS.sleep(1);
                }
                return;
            }
            var now = OffsetDateTime.now(ZoneOffset.UTC);
            var retainUntil = now.plus(retention);
            var result = handler.handle(channel, delivery, now, retainUntil,
                    event -> channels.stream().map(name -> new TaskRepository.PlannedTask(
                            event.eventType(), name, event.payload().toString(), now)).toList());
            if (result.outcome() == NotificationDeliveryHandler.Outcome.QUARANTINE_REQUIRED) {
                quarantine.persist(delivery, result.reason(), now, retainUntil);
                channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
            }
        }
    }
}
