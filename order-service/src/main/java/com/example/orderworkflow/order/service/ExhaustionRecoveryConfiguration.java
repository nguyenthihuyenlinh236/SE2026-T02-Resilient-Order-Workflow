package com.example.orderworkflow.order.service;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "order.exhaustion-recovery.enabled", havingValue = "true")
class ExhaustionRecoveryConfiguration {
    @Bean
    ExhaustionRecoveryWorker exhaustionRecoveryWorker(RecoveryCoordinator coordinator,
            @Value("${order.exhaustion-recovery.scan-interval}") Duration interval,
            @Value("${order.exhaustion-recovery.claim-lease}") Duration lease,
            @Value("${order.exhaustion-recovery.page-size:20}") int pageSize,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout,
            @Value("${order.gate.transaction-timeout-seconds:5}") int transactionTimeoutSeconds) {
        if (!Duration.ofSeconds(5).equals(interval) || !Duration.ofSeconds(30).equals(lease)) {
            throw new IllegalArgumentException("Exhaustion recovery requires the approved 5s scan and 30s lease");
        }
        if (pageSize < 1 || pageSize > 20 || lockTimeout.toMillis() < 1 || transactionTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Invalid exhaustion recovery page size or timeout");
        }
        int shutdownTimeoutSeconds = Math.multiplyExact(1 + 2 * pageSize, transactionTimeoutSeconds);
        return new ExhaustionRecoveryWorker(coordinator, interval, lease, lockTimeout, pageSize, shutdownTimeoutSeconds);
    }
}
