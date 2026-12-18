package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCursor;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Owns only the lifecycle and cursor of the ordinary recovery lane. */
final class OrdinaryRecoveryWorker implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(OrdinaryRecoveryWorker.class);
    private final RecoveryCoordinator coordinator;
    private final Duration interval;
    private final Duration lease;
    private final int pageSize;
    private final int shutdownTimeoutSeconds;
    private final AtomicBoolean ticking = new AtomicBoolean();

    private ThreadPoolTaskScheduler scheduler;
    private ScheduledFuture<?> task;
    private volatile Sweep sweep;

    private static final class Sweep {
        private RecoveryCursor cursor;
        private Map<UUID, Owner> claims = Map.of();

        private void advance(RecoveryCoordinator.Page page) {
            var next = page.next();
            Map<UUID, Owner> retained = Map.of();
            if (next != null) {
                UUID saga = next.sagaId();
                boolean rejected = page.outcomes().stream().anyMatch(outcome ->
                        saga.equals(outcome.candidate().cursor().sagaId())
                        && (outcome.disposition() == RecoveryDisposition.OWNERSHIP_REQUIRED
                            || outcome.disposition() == RecoveryDisposition.UNCLAIMED));
                if (!rejected) {
                    Owner owner = page.acquiredClaims().getOrDefault(saga, claims.get(saga));
                    if (owner != null) retained = Map.of(saga, owner);
                }
            }
            cursor = next;
            claims = retained;
        }
    }

    OrdinaryRecoveryWorker(RecoveryCoordinator coordinator, Duration interval, Duration lease,
            int pageSize, int shutdownTimeoutSeconds) {
        this.coordinator = coordinator;
        this.interval = interval;
        this.lease = lease;
        this.pageSize = pageSize;
        this.shutdownTimeoutSeconds = shutdownTimeoutSeconds;
    }

    @Override
    public synchronized void start() {
        if (sweep != null) return;
        // Keep this scheduler private so Spring cannot select it for other scheduled work.
        var lane = new ThreadPoolTaskScheduler();
        lane.setPoolSize(1);
        lane.setThreadNamePrefix("order-ordinary-recovery-");
        // Cancel future ticks, then let the bounded in-flight page finish during shutdown.
        lane.setWaitForTasksToCompleteOnShutdown(true);
        lane.setAwaitTerminationSeconds(shutdownTimeoutSeconds);
        lane.initialize();
        var scheduledSweep = new Sweep();
        sweep = scheduledSweep;
        try {
            task = lane.scheduleWithFixedDelay(() -> tick(scheduledSweep), Instant.now().plus(interval), interval);
            scheduler = lane;
        } catch (RuntimeException failure) {
            sweep = null;
            lane.destroy();
            throw failure;
        }
    }

    void tick() {
        tick(sweep);
    }

    private void tick(Sweep current) {
        if (current == null || !ticking.compareAndSet(false, true)) return;
        try {
            if (sweep != current) return;
            // The worker has no execution handles and cannot attest that a waiter stopped.
            var page = coordinator.runPage(current.cursor, pageSize, 1, lease, current.claims, Map.of());
            current.advance(page);
        } catch (RuntimeException failure) {
            // The next fixed-delay tick retries the same page. Keep identifiers out of logs.
            LOG.warn("Ordinary recovery page failed ({})", failure.getClass().getSimpleName());
        } finally {
            ticking.set(false);
        }
    }

    @Override
    public synchronized void stop() {
        if (sweep == null) return;
        sweep = null;
        task.cancel(false);
        scheduler.destroy();
        task = null;
        scheduler = null;
    }

    @Override
    public boolean isRunning() {
        return sweep != null;
    }
}
