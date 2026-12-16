package com.example.orderworkflow.payment.service;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Monotonic budget for the explicitly selected D2-B experiment. */
final class CaptureAttemptBudget {
    static final long ADAPTER_LIMIT_MS = 4250;

    enum Phase {
        REPLAY(250), AUTHORITY(750), POOL_LOCK(500), GATE(1500), EFFECT_COMMIT(1250);

        final long capMillis;

        Phase(long capMillis) {
            this.capMillis = capMillis;
        }
    }

    record Timing(Phase phase, long limitNanos, long elapsedNanos) {
        long remainingNanos() { return limitNanos - elapsedNanos; }
    }

    private final LongSupplier now;
    private final Consumer<Timing> observer;
    private final long started;
    private Phase phase;
    private long phaseStart;
    private long phaseLimit;

    CaptureAttemptBudget(LongSupplier now, Consumer<Timing> observer) {
        this.now = now;
        this.observer = observer;
        started = now.getAsLong();
        phaseStart = started;
    }

    Duration beginReplay() { return begin(Phase.REPLAY); }
    Duration beginAuthority() { return begin(Phase.AUTHORITY); }
    Duration beginLocks() { return begin(Phase.POOL_LOCK); }
    Duration beginGate() { return begin(Phase.GATE); }
    Duration beginEffect() { return begin(Phase.EFFECT_COMMIT); }

    private Duration begin(Phase next) {
        long transition = now.getAsLong();
        reportAt(transition);
        phase = next;
        phaseStart = transition;
        phaseLimit = Math.min(Duration.ofMillis(next.capMillis).toNanos(),
                Duration.ofMillis(ADAPTER_LIMIT_MS).toNanos() - (phaseStart - started));
        return remainingPhase();
    }

    void reportPhase() {
        if (observer != null && phase != null) reportAt(now.getAsLong());
    }

    private void reportAt(long end) {
        if (observer != null && phase != null) {
            observer.accept(new Timing(phase, phaseLimit, end - phaseStart));
            phase = null;
        }
    }

    Duration remainingPhase() {
        long remaining = phaseLimit - (now.getAsLong() - phaseStart);
        if (remaining <= 0) throw unavailable();
        return Duration.ofNanos(remaining);
    }

    void finishPhase() {
        remainingPhase();
    }

    static PaymentException unavailable() {
        return new PaymentException(503, "SERVICE_UNAVAILABLE", "Capture deadline expired or outcome is unavailable");
    }
}
