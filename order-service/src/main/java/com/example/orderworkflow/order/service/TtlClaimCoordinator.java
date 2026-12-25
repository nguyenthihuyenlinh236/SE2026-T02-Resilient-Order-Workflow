package com.example.orderworkflow.order.service;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;

@Component
public class TtlClaimCoordinator {
    private final OrderStateMachine machine;

    public TtlClaimCoordinator(OrderStateMachine machine) {
        this.machine = machine;
    }

    /**
     * Attempts one independent claim. The state machine's Spring proxy commits
     * before returning the token. A denied or stale candidate returns empty.
     */
    public Optional<UUID> claim(ExpiryCandidate candidate) {
        requireNoAmbientTransaction();
        return Optional.ofNullable(machine.claimExpired(candidate.orderId()));
    }

    public Optional<Claim> claimWithAuthority(ExpiryCandidate candidate) {
        requireNoAmbientTransaction();
        return Optional.ofNullable(machine.claimExpiredWithAuthority(candidate.orderId()));
    }

    private void requireNoAmbientTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("TTL claim requires no ambient transaction");
        }
    }
}
