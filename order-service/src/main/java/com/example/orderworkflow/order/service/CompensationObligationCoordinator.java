package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.UUID;

import com.example.orderworkflow.order.repository.OrderStateRepository;
import com.example.orderworkflow.order.repository.OrderStateRepository.CompensationDecision;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Observes one Order under its Saga lock. Any later write must acquire the lock and revalidate. */
@Component
public class CompensationObligationCoordinator {
    private final OrderStateRepository orders;
    private final Duration lockTimeout;

    public CompensationObligationCoordinator(OrderStateRepository orders,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout) {
        this.orders = orders;
        if (lockTimeout.toMillis() < 1) throw new IllegalArgumentException("Order lock timeout must be positive");
        this.lockTimeout = lockTimeout;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeoutString = "${order.gate.transaction-timeout-seconds:5}")
    public CompensationDecision evaluate(String orderId, UUID token, long generation) {
        return orders.evaluateCompensation(orderId, token, generation, lockTimeout);
    }
}
