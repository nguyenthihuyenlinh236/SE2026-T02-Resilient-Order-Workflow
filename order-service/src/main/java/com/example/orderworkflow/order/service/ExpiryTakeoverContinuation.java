package com.example.orderworkflow.order.service;

import java.util.Optional;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.service.CompensationContinuationCoordinator.TickResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Continues one caller-selected EXPIRING Order after a committed lease takeover. */
@Service
public class ExpiryTakeoverContinuation {
    public record ClaimedTick(Claim claim, TickResult continuation) { }

    private final OrderStateMachine machine;
    private final CompensationContinuationCoordinator compensation;

    public ExpiryTakeoverContinuation(OrderStateMachine machine, CompensationContinuationCoordinator compensation) {
        this.machine = machine;
        this.compensation = compensation;
    }

    public Optional<ClaimedTick> run(String orderId, UUID oldToken, long observedGeneration) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Expiry takeover continuation requires no ambient transaction");
        }
        var claim = machine.takeOverExpiredWithAuthority(orderId, oldToken, observedGeneration);
        if (claim == null) return Optional.empty();
        return Optional.of(new ClaimedTick(claim, compensation.tick(
                orderId, claim, ContinuationBranch.EXPIRY, Optional.empty())));
    }
}
