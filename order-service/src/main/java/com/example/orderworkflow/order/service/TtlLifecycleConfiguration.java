package com.example.orderworkflow.order.service;

import java.time.Duration;

import com.example.orderworkflow.order.repository.TtlTransactionBudget;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "order.ttl-lifecycle.enabled", havingValue = "true")
class TtlLifecycleConfiguration {
    @Bean
    TtlLifecycleWorker ttlLifecycleWorker(TtlCandidateScanner pending, ExpiringCandidateScanner expiring,
            ExpiryCompensationContinuation initial, ExpiryTakeoverContinuation takeover,
            @Value("${order.ttl-lifecycle.scan-interval:5s}") Duration interval,
            @Value("${order.ttl-lifecycle.claim-lease:30s}") Duration lease,
            @Value("${order.ttl-lifecycle.page-size:20}") int pageSize,
            @Value("${order.gate.transaction-timeout-seconds:5}") int transactionSeconds,
            @Value("${order.gate.lock-timeout:1s}") Duration lockTimeout,
            @Value("${order.ttl-lifecycle.shutdown-wait:30s}") Duration drain) {
        if (!Duration.ofSeconds(5).equals(interval) || !Duration.ofSeconds(30).equals(lease)
                || pageSize < 1 || pageSize > 20 || transactionSeconds != 5
                || !Duration.ofSeconds(1).equals(lockTimeout) || drain.toMillis() < 1) {
            throw new IllegalArgumentException("Invalid isolated TTL lifecycle configuration");
        }
        return new TtlLifecycleWorker(pending, expiring, initial, takeover,
                new TtlTransactionBudget(Duration.ofSeconds(transactionSeconds), lockTimeout),
                pageSize, interval, drain);
    }
}
