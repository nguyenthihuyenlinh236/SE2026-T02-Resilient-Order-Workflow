package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCursor;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** Owns only the lifecycle and cursor of the ordinary recovery lane. */
final class OrdinaryRecoveryWorker implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(OrdinaryRecoveryWorker.class);
    private final RecoveryCoordinator coordinator;
    private final Duration interval;
    private final Duration lease;
    private final int pageSize;
    private final int shutdownTimeoutSeconds;
    private final AtomicBoolean ticking = new AtomicBoolean();

    private final OrdinaryRecoveryDiscovery discovery;
    private final OrdinaryRecoveryHintQueue.Settings settings;
    private ScheduledThreadPoolExecutor scheduler;
    private ScheduledFuture<?> task;
    private volatile Sweep sweep;

    private record RecoveredOwner(Owner owner, long until) {}

    private static final class Sweep {
        private final OrdinaryRecoveryHintQueue hints;
        private final Map<UUID, RecoveredOwner> recoveredOwners = new LinkedHashMap<>();
        private long fallback;
        private boolean earlyAvailable;

        private Sweep(OrdinaryRecoveryHintQueue hints) {
            this.hints = hints;
        }

        private Map<UUID, Owner> currentOwners() {
            if (recoveredOwners.isEmpty()) return claims;
            long now = System.nanoTime();
            recoveredOwners.values().removeIf(owner -> now - owner.until() >= 0);
            var owners = new HashMap<>(claims);
            recoveredOwners.forEach((saga, owner) -> owners.put(saga, owner.owner()));
            return owners;
        }

        private RecoveryCursor cursor;
        private Map<UUID, Owner> claims = Map.of();

        private void advance(RecoveryCoordinator.Page page) {
            for (var outcome : page.outcomes()) {
                var saga = outcome.candidate().cursor().sagaId();
                if (page.acquiredClaims().containsKey(saga)
                        || outcome.disposition() == RecoveryDisposition.OWNERSHIP_REQUIRED
                        || outcome.disposition() == RecoveryDisposition.UNCLAIMED) {
                    recoveredOwners.remove(saga);
                }
            }
            var next = page.next();
            Map<UUID, Owner> retained = Map.of();
            if (next != null) {
                UUID saga = next.sagaId();
                boolean rejected = page.outcomes().stream().anyMatch(outcome ->
                        saga.equals(outcome.candidate().cursor().sagaId())
                        && (outcome.disposition() == RecoveryDisposition.OWNERSHIP_REQUIRED
                            || outcome.disposition() == RecoveryDisposition.UNCLAIMED));
                if (!rejected) {
                    Owner owner = page.acquiredClaims().getOrDefault(saga, currentOwners().get(saga));
                    if (owner != null) retained = Map.of(saga, owner);
                }
            }
            cursor = next;
            claims = retained;
        }
    }

    OrdinaryRecoveryWorker(RecoveryCoordinator coordinator, Duration interval, Duration lease,
            int pageSize, int shutdownTimeoutSeconds) {
        this(coordinator, interval, lease, pageSize, shutdownTimeoutSeconds, null, null);
    }

    OrdinaryRecoveryWorker(RecoveryCoordinator coordinator, Duration interval, Duration lease,
            int pageSize, int shutdownTimeoutSeconds, OrdinaryRecoveryDiscovery discovery,
            OrdinaryRecoveryHintQueue.Settings settings) {
        this.coordinator = coordinator;
        this.interval = interval;
        this.lease = lease;
        this.pageSize = pageSize;
        this.shutdownTimeoutSeconds = shutdownTimeoutSeconds;
        this.discovery = discovery;
        this.settings = settings;
    }

    @Override
    public synchronized void start() {
        if (sweep != null || ticking.get() || (scheduler != null && !scheduler.isTerminated())) return;
        var lane = new ScheduledThreadPoolExecutor(1, work -> new Thread(work, "order-ordinary-recovery-1"));
        lane.setRemoveOnCancelPolicy(true);
        lane.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler = lane;
        var hints = discovery == null ? null : new OrdinaryRecoveryHintQueue(discovery, settings, System::nanoTime);
        var current = new Sweep(hints);
        sweep = current;
        current.fallback = System.nanoTime() + interval.toNanos();
        schedule(current, interval.toNanos(), false);
    }

    private void schedule(Sweep current, long delay, boolean early) {
        long scheduledDelay = Math.max(1L, delay);
        long deadline = System.nanoTime() + scheduledDelay;
        task = scheduler.schedule(() -> {
            if (current.hints != null) {
                LOG.debug("Ordinary recovery timer early={} latenessNanos={}", early, System.nanoTime() - deadline);
            }
            tick(current, true, early);
        }, scheduledDelay, TimeUnit.NANOSECONDS);
    }

    void tick() {
        tick(sweep, false, false);
    }

    private void tick(Sweep current, boolean scheduled, boolean early) {
        if (current == null || !ticking.compareAndSet(false, true)) {
            synchronized (this) {
                if (current != null && scheduled && sweep == current) {
                    // A manual invocation is admitted already. Keep a positive fallback.
                    schedule(current, interval.toNanos(), false);
                }
            }
            return;
        }
        try {
            if (!admit(current)) return;
            // A delayed early timer becomes the fallback; never run both for the same deadline.
            if (early && System.nanoTime() - current.fallback >= 0) early = false;
            if (!early) {
                if (current.hints != null) current.hints.newWindow();
                // Preserve the exact-owner continuation and ordinary fallback path.
                current.advance(coordinator.runPage(current.cursor, pageSize, 1, lease,
                        current.currentOwners(), Map.of()));
                if (current.hints != null) {
                    // Discovery can reserve an early wake relative to the start of this fallback window.
                    current.fallback = System.nanoTime() + interval.toNanos();
                    current.earlyAvailable = true;
                }
            }
            if (current.hints != null && sweep == current) runHints(current, early);
        } catch (RuntimeException failure) {
            current.earlyAvailable = false;
            // Retain existing cursors when their read fails; the next fallback remains positive.
            LOG.warn("Ordinary recovery page failed ({})", failure.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                ticking.set(false);
                notifyAll();
                if (scheduled && sweep == current) {
                    long now = System.nanoTime();
                    if (!early && (current.hints == null || current.fallback - now <= 0)) {
                        current.fallback = now + interval.toNanos();
                    }
                    long fallbackDelay = current.fallback - now;
                    if (fallbackDelay <= 0) {
                        // An early invocation overran the deadline; serialize the fallback.
                        schedule(current, TimeUnit.MILLISECONDS.toNanos(1), false);
                    } else {
                        long delay = current.hints != null && current.earlyAvailable
                                ? current.hints.earlyDelay(fallbackDelay) : fallbackDelay;
                        boolean nextEarly = delay < fallbackDelay;
                        if (nextEarly) current.earlyAvailable = false;
                        schedule(current, delay, nextEarly);
                    }
                }
            }
        }
    }

    private void runHints(Sweep current, boolean early) {
        current.hints.discover(() -> sweep == current, interval);
        long fallbackDelay = current.fallback - System.nanoTime();
        boolean reserveEarly = !early && current.earlyAvailable && fallbackDelay > 0
                && current.hints.earlyDelay(fallbackDelay) < fallbackDelay;
        current.hints.execute(() -> sweep == current, reserveEarly, interval, candidate -> {
            if (!admit(current)) return RecoveryDisposition.NO_CHANGE;
            var saga = candidate.cursor().sagaId();
            var previousOwner = current.currentOwners().get(saga);
            if (previousOwner != null && candidate.observedGeneration() > previousOwner.generation()) {
                current.recoveredOwners.remove(saga);
                if (current.claims.containsKey(saga)) current.claims = Map.of();
                previousOwner = null;
            }
            if (previousOwner == null && current.recoveredOwners.size() >= settings.readyCapacity()) {
                return null; // Preserve completed recovery owners instead of admitting a new claim.
            }
            long admittedAt = System.nanoTime();
            var result = coordinator.admitOrdinaryHint(candidate, previousOwner, lease);
            // Only remember an owner after its admitted recovery finished. Queues never hold ownership.
            if (result.acquiredOwner() != null) {
                current.recoveredOwners.put(saga, new RecoveredOwner(result.acquiredOwner(), admittedAt + lease.toNanos()));
            }
            return result.disposition();
        }, candidate -> {
            var saga = candidate.cursor().sagaId();
            current.recoveredOwners.remove(saga);
            if (current.claims.containsKey(saga)) current.claims = Map.of();
        });
    }

    // Linearize admission against stop without holding the lifecycle monitor across DB work.
    private synchronized boolean admit(Sweep current) {
        return sweep == current;
    }

    @Override
    public void stop() {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(shutdownTimeoutSeconds);
        ScheduledThreadPoolExecutor retiring;
        synchronized (this) {
            if (sweep == null) return;
            sweep = null;
            task.cancel(false);
            retiring = scheduler;
            retiring.shutdown();
        }
        try {
            retiring.awaitTermination(shutdownTimeoutSeconds, TimeUnit.SECONDS);
            synchronized (this) {
                long remaining;
                while (ticking.get() && (remaining = end - System.nanoTime()) > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return sweep != null;
    }
}
