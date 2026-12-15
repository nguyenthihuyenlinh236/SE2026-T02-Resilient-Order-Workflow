package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Applies a committed Inventory proof. Does not authorize dispatch or contact Inventory. */
@Service
public class InventoryCompensationProgress {
    private final OrderStateRepository orders;
    private final Duration lockTimeout;

    public InventoryCompensationProgress(OrderStateRepository orders,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout) {
        if (lockTimeout.toMillis() < 1) throw new IllegalArgumentException("Order lock timeout must be positive");
        this.orders = orders;
        this.lockTimeout = lockTimeout;
    }

    /** True for an applied result or an exact completed replay under the current claim. */
    public boolean advance(String orderId, UUID token, long generation, UUID evidenceId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Inventory compensation requires no ambient transaction");
        }
        return orders.applyInventoryCompensation(orderId, token, generation, evidenceId, lockTimeout);
    }
}
