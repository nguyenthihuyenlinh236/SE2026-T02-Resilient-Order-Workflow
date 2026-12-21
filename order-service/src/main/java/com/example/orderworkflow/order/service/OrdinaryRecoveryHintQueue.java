package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCandidate;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single-invocation state. Queues contain read snapshots only, never claims. */
final class OrdinaryRecoveryHintQueue {
    private static final Logger LOG = LoggerFactory.getLogger(OrdinaryRecoveryHintQueue.class);

    private record Eligible(RecoveryCandidate candidate, long since) {}

    record Settings(int chunks, int chunkSize, int readyCapacity, int futureCapacity,
            int retryCapacity, int admissions, Duration discoveryBudget, Duration executionBudget) {
        Settings {
            if (chunks < 1 || chunks > 8 || chunkSize < 1 || chunkSize > 20
                    || readyCapacity < 1 || readyCapacity > 160 || futureCapacity < 1 || futureCapacity > 160
                    || retryCapacity < 1 || retryCapacity > 160 || admissions < 1 || admissions > 20
                    || !valid(discoveryBudget) || !valid(executionBudget)) {
                throw new IllegalArgumentException("Invalid expiry-aware recovery budget or queue capacity");
            }
        }

        private static boolean valid(Duration budget) {
            return !budget.isNegative() && !budget.isZero() && budget.compareTo(Duration.ofSeconds(5)) <= 0;
        }
    }

    private final OrdinaryRecoveryDiscovery discovery;
    private final Settings settings;
    private final LongSupplier clock;
    private final Map<RecoveryCandidate, Long> ready = new LinkedHashMap<>();
    private final Map<RecoveryCandidate, Long> future = new LinkedHashMap<>();
    private final Map<RecoveryCandidate, Long> retry = new LinkedHashMap<>();
    private UUID cursor;
    private UUID fence;
    private boolean preferRetry;
    private int remainingChunks;
    private int remainingAdmissions;
    private long discoveryNanos;
    private long executionNanos;

    OrdinaryRecoveryHintQueue(OrdinaryRecoveryDiscovery discovery, Settings settings, LongSupplier clock) {
        this.discovery = discovery;
        this.settings = settings;
        this.clock = clock;
    }

    void newWindow() {
        remainingChunks = settings.chunks();
        remainingAdmissions = settings.admissions();
        discoveryNanos = settings.discoveryBudget().toNanos();
        executionNanos = settings.executionBudget().toNanos();
    }

    void discover(BooleanSupplier running, Duration fallback) {
        promote();
        // No wrap on the same invocation. Only a subsequent discovery opens the next fence.
        long start = clock.getAsLong();
        try {
            if (!running.getAsBoolean() || remainingChunks == 0 || discoveryNanos <= 0) return;
            if (fence == null) fence = discovery.fence();
            while (fence != null && remainingChunks > 0 && running.getAsBoolean()
                    && clock.getAsLong() - start < discoveryNanos && ready.size() < settings.readyCapacity()) {
                remainingChunks--;
                var rows = discovery.chunk(cursor, fence, settings.chunkSize());
                long sampledBy = clock.getAsLong();
                boolean classified = true;
                for (var hint : rows) {
                    var candidate = hint.candidate();
                    if (candidate != null && !contains(candidate)) {
                        if (hint.waitForLease().isZero()) {
                            if (ready.size() == settings.readyCapacity()) {
                                classified = false;
                                break;
                            }
                            ready.put(candidate, sampledBy);
                        } else if (hint.waitForLease().compareTo(fallback) < 0) {
                            if (future.size() == settings.futureCapacity()) {
                                classified = false;
                                break;
                            }
                            // Convert a DB-relative duration conservatively at receipt.
                            future.put(candidate, sampledBy + hint.waitForLease().toNanos());
                        }
                    }
                    cursor = hint.stepId();
                }
                if (!classified) return;
                if (rows.size() < settings.chunkSize() || fence.equals(cursor)) {
                    cursor = null;
                    fence = null;
                    return;
                }
            }
        } finally {
            discoveryNanos -= clock.getAsLong() - start;
        }
    }

    private boolean contains(RecoveryCandidate candidate) {
        return ready.containsKey(candidate) || future.containsKey(candidate) || retry.containsKey(candidate);
    }

    private void promote() {
        long now = clock.getAsLong();
        var iterator = future.entrySet().iterator();
        while (iterator.hasNext() && ready.size() < settings.readyCapacity()) {
            var entry = iterator.next();
            if (now - entry.getValue() >= 0) {
                ready.put(entry.getKey(), entry.getValue());
                iterator.remove();
            }
        }
    }

    void execute(BooleanSupplier running, boolean reserveEarly, Duration fallback, Admission admission,
            Consumer<RecoveryCandidate> discarded) {
        long start = clock.getAsLong();
        try {
            while (remainingAdmissions > (reserveEarly ? 1 : 0) && running.getAsBoolean()
                    && clock.getAsLong() - start < executionNanos) {
                promote();
                var eligible = next();
                if (eligible == null) return;
                remainingAdmissions--;
                var candidate = eligible.candidate();
                long started = clock.getAsLong();
                var result = admission.recover(candidate);
                LOG.debug("Ordinary recovery hint disposition={} queueNanos={} admissionNanos={}",
                        result == null ? "DEFERRED" : result, started - eligible.since(), clock.getAsLong() - started);
                if ((result == null || result == RecoveryDisposition.DATABASE_REJECTED) && retry.size() < settings.retryCapacity()) {
                    retry.put(candidate, clock.getAsLong() + fallback.toNanos());
                } else if (result == RecoveryDisposition.OWNERSHIP_REQUIRED
                        || result == RecoveryDisposition.UNCLAIMED) {
                    discarded.accept(candidate);
                }
            }
        } finally {
            executionNanos -= clock.getAsLong() - start;
        }
    }

    private Eligible next() {
        if (preferRetry || ready.isEmpty()) {
            var iterator = retry.entrySet().iterator();
            long now = clock.getAsLong();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (now - entry.getValue() >= 0) {
                    var candidate = new Eligible(entry.getKey(), entry.getValue());
                    iterator.remove();
                    preferRetry = false;
                    return candidate;
                }
            }
        }
        var iterator = ready.entrySet().iterator();
        if (!iterator.hasNext()) return null;
        var entry = iterator.next();
        var candidate = new Eligible(entry.getKey(), entry.getValue());
        iterator.remove();
        preferRetry = true;
        return candidate;
    }

    long earlyDelay(long remainingFallback) {
        if (remainingAdmissions == 0 || executionNanos <= 0) return remainingFallback;
        long now = clock.getAsLong();
        long delay = remainingFallback;
        for (long deadline : future.values()) {
            long remaining = deadline - now;
            if (remaining > 0) delay = Math.min(delay, remaining);
        }
        return delay;
    }

    @FunctionalInterface
    interface Admission {
        /** Null defers this candidate without calling the claim authority. */
        RecoveryDisposition recover(RecoveryCandidate candidate);
    }
}
