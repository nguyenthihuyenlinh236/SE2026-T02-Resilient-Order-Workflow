package com.example.orderworkflow.notification.worker;

import java.time.Duration;
import java.util.List;

record WorkerRetryPolicy(List<Duration> backoff, Duration background) {
    static final int MAIN_ATTEMPTS = 8;

    WorkerRetryPolicy {
        backoff = List.copyOf(backoff);
        if (backoff.size() != MAIN_ATTEMPTS - 1 || backoff.stream().anyMatch(WorkerRetryPolicy::invalid)
                || invalid(background)) {
            throw new IllegalArgumentException("Worker requires seven positive retry intervals and a background interval");
        }
    }

    private static boolean invalid(Duration duration) {
        return duration == null || duration.compareTo(Duration.ofMillis(1)) < 0;
    }

    Duration after(int attempt) {
        return attempt < MAIN_ATTEMPTS ? backoff.get(attempt - 1) : background;
    }
}
