package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Apply an already committed Order evidence row. Never contacts the owner or authorizes a SEND. */
@Service
public class RefundEvidenceProgress {
    private final OrderStateRepository orders;
    private final Duration lockTimeout;

    public RefundEvidenceProgress(OrderStateRepository orders,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout) {
        if (lockTimeout.toMillis() < 1) throw new IllegalArgumentException("Order lock timeout must be positive");
        this.orders = orders;
        this.lockTimeout = lockTimeout;
    }

    /** True only for a completed application or an exact replay under a live claim. */
    public boolean advance(String orderId, UUID token, long generation, UUID evidenceId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund progress requires no ambient transaction");
        }
        return orders.applyRefundEvidence(orderId, token, generation, evidenceId, lockTimeout);
    }
}
