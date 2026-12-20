package com.example.orderworkflow.order.service;

import java.time.Duration;

import com.example.orderworkflow.order.repository.TtlTransactionBudget;
import org.springframework.context.SmartLifecycle;

/** Creates the actual worker with a shorter scheduler delay for deterministic integration fixtures. */
public final class TtlWorkerTestFixture {
    private TtlWorkerTestFixture() { }

    public static SmartLifecycle worker(TtlCandidateScanner pending, ExpiringCandidateScanner expiring,
            ExpiryCompensationContinuation initial, ExpiryTakeoverContinuation takeover) {
        return new TtlLifecycleWorker(pending, expiring, initial, takeover,
                new TtlTransactionBudget(Duration.ofSeconds(5), Duration.ofSeconds(1)),
                20, Duration.ofMillis(30), Duration.ofMillis(50));
    }
}
