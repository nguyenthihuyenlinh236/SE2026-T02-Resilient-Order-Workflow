package com.example.orderworkflow.notification.worker;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jmx.export.annotation.ManagedAttribute;
import org.springframework.jmx.export.annotation.ManagedResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ManagedResource(objectName = "com.example.orderworkflow.notification:type=TaskWorker")
public class NotificationTaskWorker {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationTaskWorker.class);
    private final WorkerRepository repository;
    private final NotificationProvider provider;
    private final WorkerRetryPolicy policy;
    private final Duration lease;
    private final int batch;
    private final AtomicLong retryCount = new AtomicLong();
    private final AtomicLong recoveryCount = new AtomicLong();
    private final AtomicLong staleCount = new AtomicLong();
    private volatile WorkerRepository.Backlog lastBacklog = new WorkerRepository.Backlog(0, 0, 0, 0);
    private long lastHistoricalHold = -1;
    private long lastBackground = -1;

    NotificationTaskWorker(WorkerRepository repository, NotificationProvider provider,
                           WorkerRetryPolicy policy, Duration lease, int batch) {
        this.repository = repository;
        this.provider = provider;
        this.policy = policy;
        this.lease = lease;
        this.batch = batch;
    }

    @Scheduled(fixedDelayString = "${notification.worker.poll-interval}")
    void poll() {
        try {
            for (int index = 0; index < batch; index++) {
                if (!processOne()) {
                    break;
                }
            }
            var backlog = repository.backlog();
            lastBacklog = backlog;
            LOG.debug("Notification worker metrics pending={} unknown={} background={} retry={} recovery={} stale={} historical_hold={}",
                    backlog.pending(), backlog.unknown(), backlog.background(), retryCount.get(), recoveryCount.get(),
                    staleCount.get(), backlog.historicalHold());
            if (backlog.background() > 0 && backlog.background() != lastBackground) {
                LOG.warn("Notification tasks waiting in background retry: {}", backlog.background());
            }
            lastBackground = backlog.background();
            if (backlog.historicalHold() > 0 && backlog.historicalHold() != lastHistoricalHold) {
                LOG.warn("Notification worker historical attempts held without a persisted retry schedule: {}",
                        backlog.historicalHold());
            }
            lastHistoricalHold = backlog.historicalHold();
        } catch (RuntimeException error) {
            LOG.warn("Notification worker poll failed: {}", error.getClass().getSimpleName());
        }
    }

    @ManagedAttribute
    public long getPending() {
        return lastBacklog.pending();
    }

    @ManagedAttribute
    public long getUnknown() {
        return lastBacklog.unknown();
    }

    @ManagedAttribute
    public long getBackground() {
        return lastBacklog.background();
    }

    @ManagedAttribute
    public long getHistoricalHold() {
        return lastBacklog.historicalHold();
    }

    @ManagedAttribute
    public long getRetries() {
        return retryCount.get();
    }

    @ManagedAttribute
    public long getRecoveries() {
        return recoveryCount.get();
    }

    @ManagedAttribute
    public long getStaleCompletions() {
        return staleCount.get();
    }

    boolean processOne() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Worker poll requires its own transaction boundaries");
        }
        var recovered = repository.recoverExpired();
        if (recovered.isPresent()) {
            recoveryCount.incrementAndGet();
            var recovery = recovered.get();
            LOG.info("Notification worker recovered taskId={} eventId={}", recovery.taskId(), safeEventId(recovery.eventId()));
            warnBackground(recovery.attempt());
            return true;
        }
        var available = repository.claim(policy, lease);
        if (available.isEmpty()) {
            return false;
        }
        var claim = available.get();
        NotificationProvider.Result result;
        try {
            result = resolve(claim);
        } catch (RuntimeException error) {
            result = new NotificationProvider.Result(NotificationProvider.State.UNKNOWN, null);
        }
        var outcome = switch (result.state()) {
            case SENT -> WorkerRepository.Outcome.SENT;
            case FAILED -> WorkerRepository.Outcome.FAILED;
            case RETRYABLE_FAILURE -> WorkerRepository.Outcome.RETRYABLE_FAILURE;
            case UNKNOWN, ABSENT -> WorkerRepository.Outcome.UNKNOWN;
        };
        if (!repository.complete(claim, outcome, result.receipt())) {
            staleCount.incrementAndGet();
        } else if (outcome == WorkerRepository.Outcome.UNKNOWN || outcome == WorkerRepository.Outcome.RETRYABLE_FAILURE) {
            retryCount.incrementAndGet();
            LOG.info("Notification worker retry taskId={} eventId={} outcome={}",
                    claim.taskId(), safeEventId(claim.eventId()), outcome);
            warnBackground(claim.attempt());
        } else if (outcome == WorkerRepository.Outcome.FAILED) {
            LOG.warn("Notification provider reported a definitive failure taskId={} eventId={}",
                    claim.taskId(), safeEventId(claim.eventId()));
        }
        return true;
    }

    private NotificationProvider.Result resolve(WorkerRepository.Claim claim) {
        if (claim.reconcile()) {
            LOG.info("Notification worker reconciling taskId={} eventId={}", claim.taskId(), safeEventId(claim.eventId()));
            var result = provider.query(claim.notificationId(), claim.snapshot());
            if (result.state() == NotificationProvider.State.RETRYABLE_FAILURE) {
                return new NotificationProvider.Result(NotificationProvider.State.UNKNOWN, null);
            }
            if (result.state() != NotificationProvider.State.ABSENT) {
                return result;
            }
        }
        return provider.send(claim.notificationId(), claim.snapshot());
    }

    private static String safeEventId(String eventId) {
        return eventId != null && eventId.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
                ? eventId : "[redacted]";
    }

    private void warnBackground(int attempt) {
        if (attempt == WorkerRetryPolicy.MAIN_ATTEMPTS) {
            LOG.warn("Notification task entered background retry");
        }
    }
}
