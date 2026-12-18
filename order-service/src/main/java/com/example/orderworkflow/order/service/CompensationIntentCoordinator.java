package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository.CompensationMaterialization;
import com.example.orderworkflow.order.repository.OrderStateRepository.ContinuationBranch;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Caller-driven intent creation. A committed intent conveys no dispatch authority. */
@Component
public class CompensationIntentCoordinator {
    private final OrderStateRepository orders;
    private final Duration lockTimeout;

    public CompensationIntentCoordinator(OrderStateRepository orders,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout) {
        this.orders = orders;
        if (lockTimeout.toMillis() < 1) throw new IllegalArgumentException("Order lock timeout must be positive");
        this.lockTimeout = lockTimeout;
    }

    public CompensationMaterialization materialize(String orderId, UUID token, long generation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Compensation intent requires no ambient transaction");
        }
        return orders.materializeCompensation(orderId, token, generation, lockTimeout);
    }

    public CompensationMaterialization materializeContinuation(String orderId, UUID token, long generation,
            ContinuationBranch branch) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Compensation intent requires no ambient transaction");
        }
        return orders.materializeContinuation(orderId, token, generation, lockTimeout, branch);
    }
}
