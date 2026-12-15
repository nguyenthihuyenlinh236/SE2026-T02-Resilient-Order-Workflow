package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCandidate;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCursor;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import com.example.orderworkflow.order.repository.DurableRetryRepository.StoppedExecution;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit entry point for one bounded pass over enrolled schedules. */
@Service
public class RecoveryCoordinator {
    private final DurableRetryRepository retry;

    public RecoveryCoordinator(DurableRetryRepository retry) {
        this.retry = retry;
    }

    public record Outcome(RecoveryCandidate candidate, RecoveryDisposition disposition) {}

    /** Retain acquired claims across pages. A null cursor starts a fresh sweep. */
    public record Page(List<Outcome> outcomes, RecoveryCursor next, Map<UUID, Owner> acquiredClaims) {}

    public Page runPage(RecoveryCursor after, int pageSize, int perSaga, Duration lease,
            Map<UUID, Owner> currentClaims, Map<UUID, StoppedExecution> stoppedExecutions) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Recovery coordinator requires committed caller state");
        }
        if (pageSize < 1 || pageSize > 99 || perSaga < 1 || perSaga > pageSize
                || lease.toMillis() < 1) {
            throw new IllegalArgumentException("Invalid recovery page, per-Saga limit or lease");
        }
        var owners = new HashMap<>(Map.copyOf(currentClaims));
        var stopped = Map.copyOf(stoppedExecutions);
        var acquired = new HashMap<UUID, Owner>();
        var outcomes = new ArrayList<Outcome>();
        var candidates = retry.scanRecovery(after, pageSize + 1);
        RecoveryCursor last = after;
        UUID lastSaga = null;
        int count = 0;
        for (var candidate : candidates) {
            UUID saga = candidate.cursor().sagaId();
            if (!saga.equals(lastSaga)) {
                lastSaga = saga;
                count = 0;
            }
            if (outcomes.size() == pageSize || count == perSaga) {
                return new Page(List.copyOf(outcomes), last, Map.copyOf(acquired));
            }
            try {
                var result = retry.recoverCandidate(candidate, owners.get(saga),
                        stopped.get(candidate.cursor().stepId()), lease);
                if (result.acquiredOwner() != null) {
                    owners.put(saga, result.acquiredOwner());
                    acquired.put(saga, result.acquiredOwner());
                }
                outcomes.add(new Outcome(candidate, result.disposition()));
            } catch (DataAccessException rejected) {
                outcomes.add(new Outcome(candidate, RecoveryDisposition.DATABASE_REJECTED));
            }
            last = candidate.cursor();
            count++;
        }
        return new Page(List.copyOf(outcomes), null, Map.copyOf(acquired));
    }
}
