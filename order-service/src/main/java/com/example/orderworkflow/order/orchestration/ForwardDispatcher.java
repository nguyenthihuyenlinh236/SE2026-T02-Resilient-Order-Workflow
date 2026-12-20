package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaRepository.ForwardClaim;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** Schedules initial and resumable unenrolled forward work. Durable retry remains with recovery. */
final class ForwardDispatcher implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(ForwardDispatcher.class);
    private final ForwardRunner runner;
    private final SagaRepository sagas;
    private final Duration interval;
    private final Duration lease;
    private final Duration drain;
    private final int capacity;
    private final Object admission = new Object();
    private volatile boolean running;
    private ScheduledThreadPoolExecutor executor;
    private ScheduledFuture<?> task;

    ForwardDispatcher(ForwardRunner runner, SagaRepository sagas, Duration interval,
            Duration lease, Duration drain, int capacity) {
        this.runner = runner;
        this.sagas = sagas;
        this.interval = interval;
        this.lease = lease;
        this.drain = drain;
        this.capacity = capacity;
    }

    @Override
    public void start() {
        synchronized (admission) {
            if (running) return;
            if (executor != null && !executor.isTerminated()) {
                throw new IllegalStateException("Previous forward dispatcher is still draining");
            }
            // Handles are a bounded cache of claims this execution actually acquired.
            // A restart starts with an empty cache and never reconstitutes old authority.
            var claims = new ArrayDeque<ForwardClaim>();
            executor = new ScheduledThreadPoolExecutor(1, action -> {
                var thread = new Thread(action, "order-forward-dispatcher");
                thread.setDaemon(true);
                return thread;
            });
            running = true;
            task = executor.scheduleWithFixedDelay(() -> tick(claims), interval.toMillis(),
                    interval.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private void tick(ArrayDeque<ForwardClaim> claims) {
        if (!admit()) return;
        try {
            if (claims.size() < capacity) runner.claimNext(lease).ifPresent(claims::addLast);
        } catch (RuntimeException failure) {
            LOG.warn("Forward discovery failed ({})", failure.getClass().getSimpleName());
        }
        if (claims.isEmpty() || !admit()) return;

        var handle = claims.removeFirst();
        boolean retain = true;
        try {
            retain = sagas.isLiveForwardClaim(handle);
            if (retain && admit()) runner.runOnce(handle);
        } catch (RuntimeException failure) {
            LOG.warn("Forward action failed ({})", failure.getClass().getSimpleName());
        } finally {
            // A transient database error or WAITING outcome cannot invalidate a persisted claim.
            if (retain) claims.addLast(handle);
        }
    }

    private boolean admit() {
        synchronized (admission) {
            return running;
        }
    }

    @Override
    public void stop() {
        ScheduledThreadPoolExecutor stopped;
        synchronized (admission) {
            if (executor == null) return;
            running = false;
            task.cancel(false);
            stopped = executor;
            stopped.shutdown();
        }
        try {
            if (!stopped.awaitTermination(drain.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.error("Forward dispatcher still draining after {} ms; overlapping restart refused", drain.toMillis());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("Forward dispatcher drain interrupted; termination has not been verified");
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
