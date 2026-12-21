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
    private boolean discoveryTurn = true;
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
            discoveryTurn = true;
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
        // Alternate when both kinds of work are available; use the other turn if idle.
        boolean triedDiscovery = discoveryTurn && claims.size() < capacity;
        if (triedDiscovery && discoverAndRun(claims)) {
            discoveryTurn = false;
            return;
        }

        // A discarded handle uses no action slot. Each discard shrinks this bounded queue.
        while (admit() && !claims.isEmpty()) {
            if (runClaim(claims, claims.removeFirst())) {
                discoveryTurn = true;
                return;
            }
        }

        if (!triedDiscovery && admit() && discoverAndRun(claims)) {
            discoveryTurn = false;
        }
    }

    private boolean discoverAndRun(ArrayDeque<ForwardClaim> claims) {
        try {
            var claimed = runner.claimNext(lease);
            if (claimed.isEmpty()) return false;

            // A successor must run on this tick. Drop any superseded local handle
            // for this Order before the new handle can enter the continuation queue.
            var handle = claimed.get();
            claims.removeIf(previous -> previous.orderId().equals(handle.orderId()));
            if (admit()) runClaim(claims, handle);
            return true;
        } catch (RuntimeException failure) {
            LOG.warn("Forward discovery failed ({})", failure.getClass().getSimpleName());
            return false;
        }
    }

    private boolean runClaim(ArrayDeque<ForwardClaim> claims, ForwardClaim handle) {
        boolean retain = true;
        try {
            retain = sagas.isLiveForwardClaim(handle);
            if (!retain) return false;
            if (admit()) runner.runOnce(handle);
        } catch (RuntimeException failure) {
            LOG.warn("Forward action failed ({})", failure.getClass().getSimpleName());
        } finally {
            // A transient read failure or WAITING outcome cannot invalidate a persisted claim.
            if (retain) claims.addLast(handle);
        }
        return true;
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
