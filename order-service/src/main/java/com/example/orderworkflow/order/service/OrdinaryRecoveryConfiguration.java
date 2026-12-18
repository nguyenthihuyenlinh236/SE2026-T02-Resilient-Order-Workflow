package com.example.orderworkflow.order.service;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "order.ordinary-recovery.enabled", havingValue = "true")
class OrdinaryRecoveryConfiguration {
    @Bean
    OrdinaryRecoveryWorker ordinaryRecoveryWorker(RecoveryCoordinator coordinator,
            @Value("${order.ordinary-recovery.scan-interval}") Duration interval,
            @Value("${order.ordinary-recovery.claim-lease}") Duration lease,
            @Value("${order.ordinary-recovery.page-size:20}") int pageSize,
            @Value("${order.dispatch.transaction-timeout-seconds:5}") int transactionTimeoutSeconds) {
        if (!Duration.ofSeconds(5).equals(interval) || !Duration.ofSeconds(30).equals(lease)) {
            throw new IllegalArgumentException("Ordinary recovery requires the approved 5s scan and 30s lease");
        }
        if (pageSize < 1 || pageSize > 20 || transactionTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Invalid ordinary recovery page size or timeout");
        }
        int shutdownTimeoutSeconds = Math.multiplyExact(1 + pageSize, transactionTimeoutSeconds);
        return new OrdinaryRecoveryWorker(coordinator, interval, lease, pageSize, shutdownTimeoutSeconds);
    }
}
