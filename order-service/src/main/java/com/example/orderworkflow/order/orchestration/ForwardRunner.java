package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.ForwardProgress;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaRepository.ForwardClaim;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Caller-driven forward work. Recovery owns expired leases and all retry/query scheduling. */
public final class ForwardRunner {
    public enum Outcome { BUSY, WAITING, OBSERVED, UNRESOLVED, ADVANCED }

    // One forward action per process. Inbound Gate and Evidence never acquire this permit.
    private final Semaphore lane = new Semaphore(1);
    private final SagaRepository saga;
    private final ForwardSagaOrchestrator orchestrator;
    private final ForwardProgress progress;

    public ForwardRunner(SagaRepository saga, ForwardSagaOrchestrator orchestrator, ForwardProgress progress) {
        this.saga = saga;
        this.orchestrator = orchestrator;
        this.progress = progress;
    }

    public Optional<ForwardClaim> claimNext(Duration lease) {
        requireOutsideTransaction();
        if (!lane.tryAcquire()) return Optional.empty();
        try {
            return saga.claimNextInitialReserve(lease);
        } finally {
            lane.release();
        }
    }

    /** Execute at most one action with an existing claim. The caller retains the claim between calls. */
    public Outcome runOnce(ForwardClaim claimed) {
        requireOutsideTransaction();
        if (!lane.tryAcquire()) return Outcome.BUSY;
        try {
            var claim = claimed.claim();
            var work = saga.findForwardWork(claimed.orderId(), claim);
            if (work.isEmpty()) return Outcome.WAITING;
            var action = work.get();
            if (action.evidenceId() != null) {
                return progress.advance(claimed.orderId(), claim.token(), claim.generation(), action.evidenceId())
                        ? Outcome.ADVANCED : Outcome.WAITING;
            }
            return orchestrator.dispatchFirst(action.stepId(), claim).httpStatus() == 200
                    ? Outcome.OBSERVED : Outcome.UNRESOLVED;
        } catch (IOException unavailable) {
            return Outcome.UNRESOLVED;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.UNRESOLVED;
        } finally {
            lane.release();
        }
    }

    private static void requireOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Forward runner requires committed Order state");
        }
    }
}
