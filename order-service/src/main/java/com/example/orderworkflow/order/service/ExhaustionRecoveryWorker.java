package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.orderworkflow.order.repository.OrderStateRepository.ExhaustionCursor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Owns only the lifecycle and cursor of the proof-only recovery lane. */
final class ExhaustionRecoveryWorker implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(ExhaustionRecoveryWorker.class);
    private final RecoveryCoordinator coordinator;
    private final Duration interval;
    private final Duration lease;
    private final Duration lockTimeout;
    private final int pageSize;
    private final int shutdownTimeoutSeconds;
    private final AtomicBoolean ticking = new AtomicBoolean();

    private ThreadPoolTaskScheduler scheduler;
    private ScheduledFuture<?> task;
    private volatile Sweep sweep;

    private static final class Sweep {
        private ExhaustionCursor cursor;
    }

    ExhaustionRecoveryWorker(RecoveryCoordinator coordinator, Duration interval, Duration lease, Duration lockTimeout,
            int pageSize, int shutdownTimeoutSeconds) {
        this.coordinator = coordinator;
        this.interval = interval;
        this.lease = lease;
        this.lockTimeout = lockTimeout;
        this.pageSize = pageSize;
        this.shutdownTimeoutSeconds = shutdownTimeoutSeconds;
    }

    @Override
    public synchronized void start() {
        if (sweep != null) return;
        // Keep this scheduler private so Spring cannot select it for other scheduled work.
        var lane = new ThreadPoolTaskScheduler();
        lane.setPoolSize(1);
        lane.setThreadNamePrefix("order-exhaustion-recovery-");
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
            var page = coordinator.runExhaustionPage(current.cursor, pageSize, 1, lease, lockTimeout, Map.of());
            current.cursor = page.next();
        } catch (RuntimeException failure) {
            // The next fixed-delay tick retries the same page. Keep identifiers out of logs.
            LOG.warn("Exhaustion recovery page failed ({})", failure.getClass().getSimpleName());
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
