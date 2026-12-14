package com.example.orderworkflow.payment.service;

import java.time.Duration;
import java.util.function.LongSupplier;

/** Monotonic budget for the explicitly selected D2-B experiment. */
final class CaptureAttemptBudget {
    private final LongSupplier now;
    private final long started;
    private long phaseStart;
    private long phaseLimit;

    CaptureAttemptBudget(LongSupplier now) {
        this.now = now;
        started = now.getAsLong();
        phaseStart = started;
    }

    Duration beginReplay() { return begin(250); }
    Duration beginAuthority() { return begin(750); }
    Duration beginLocks() { return begin(500); }
    Duration beginGate() { return begin(1500); }
    Duration beginEffect() { return begin(1250); }

    private Duration begin(long millis) {
        phaseStart = now.getAsLong();
        phaseLimit = Math.min(Duration.ofMillis(millis).toNanos(),
                Duration.ofMillis(4250).toNanos() - (phaseStart - started));
        return remainingPhase();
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
