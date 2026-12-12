package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.ForwardProgress;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "order.forward-runner.enabled", havingValue = "true")
class ForwardRunnerConfiguration {
    @Bean
    ForwardRunner forwardRunner(SagaRepository saga, SagaPersistenceRepository persistence, ForwardProgress progress,
            ObjectMapper json,
            @Value("${order.forward-runner.inventory-origin}") URI inventoryOrigin,
            @Value("${order.forward-runner.inventory-token}") String inventoryToken,
            @Value("${order.forward-runner.payment-origin}") URI paymentOrigin,
            @Value("${order.forward-runner.payment-token}") String paymentToken,
            @Value("${order.forward-runner.http-timeout}") Duration timeout) throws NoSuchAlgorithmException {
        var trust = SSLContext.getDefault();
        var inventory = new ForwardHttpClient(inventoryOrigin, inventoryToken, timeout, trust, json);
        var payment = new ForwardHttpClient(paymentOrigin, paymentToken, timeout, trust, json);
        return new ForwardRunner(saga, new ForwardSagaOrchestrator(saga, persistence, inventory, payment), progress);
    }
}
