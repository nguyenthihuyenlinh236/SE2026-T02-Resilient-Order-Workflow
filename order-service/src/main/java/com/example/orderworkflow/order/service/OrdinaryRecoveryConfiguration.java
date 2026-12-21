package com.example.orderworkflow.order.service;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "order.ordinary-recovery.enabled", havingValue = "true")
class OrdinaryRecoveryConfiguration {
    @Bean
    OrdinaryRecoveryWorker ordinaryRecoveryWorker(RecoveryCoordinator coordinator,
            ObjectProvider<OrdinaryRecoveryDiscovery> discovery,
            ObjectProvider<OrdinaryRecoveryHintQueue.Settings> hints,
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
        var settings = hints.getIfAvailable();
        int transactions = settings == null ? 1 + pageSize
                : 2 + pageSize + settings.chunks() + settings.admissions();
        int shutdownTimeoutSeconds = Math.multiplyExact(transactions, transactionTimeoutSeconds);
        return new OrdinaryRecoveryWorker(coordinator, interval, lease, pageSize, shutdownTimeoutSeconds,
                discovery.getIfAvailable(), settings);
    }

    @Bean
    @ConditionalOnProperty(name = "order.ordinary-recovery.expiry-aware.enabled", havingValue = "true")
    OrdinaryRecoveryDiscovery ordinaryRecoveryDiscovery(JdbcTemplate jdbc) {
        return new OrdinaryRecoveryDiscovery(jdbc);
    }

    @Bean
    @ConditionalOnProperty(name = "order.ordinary-recovery.expiry-aware.enabled", havingValue = "true")
    OrdinaryRecoveryHintQueue.Settings ordinaryRecoveryHintSettings(
            @Value("${order.ordinary-recovery.expiry-aware.chunks}") int chunks,
            @Value("${order.ordinary-recovery.expiry-aware.chunk-size}") int chunkSize,
            @Value("${order.ordinary-recovery.expiry-aware.ready-capacity}") int ready,
            @Value("${order.ordinary-recovery.expiry-aware.future-capacity}") int future,
            @Value("${order.ordinary-recovery.expiry-aware.retry-capacity}") int retry,
            @Value("${order.ordinary-recovery.expiry-aware.admissions}") int admissions,
            @Value("${order.ordinary-recovery.expiry-aware.discovery-budget}") Duration discoveryBudget,
            @Value("${order.ordinary-recovery.expiry-aware.execution-budget}") Duration executionBudget) {
        return new OrdinaryRecoveryHintQueue.Settings(chunks, chunkSize, ready, future, retry, admissions,
                discoveryBudget, executionBudget);
    }
}
