package com.example.orderworkflow.order.orchestration;

import com.example.orderworkflow.order.repository.SagaRepository;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "order.forward-dispatcher.enabled", havingValue = "true")
class ForwardDispatcherConfiguration {
    @Bean
    ForwardDispatcher forwardDispatcher(ForwardRunner runner, SagaRepository sagas,
            @Value("${order.forward-dispatcher.interval}") Duration interval,
            @Value("${order.forward-dispatcher.lease}") Duration lease,
            @Value("${order.forward-dispatcher.drain}") Duration drain,
            @Value("${order.forward-dispatcher.capacity}") int capacity) {
        if (interval.toMillis() < 1 || lease.compareTo(interval) <= 0 || drain.toMillis() < 1 || capacity < 1) {
            throw new IllegalArgumentException("Invalid forward dispatcher cadence, lease, drain or capacity");
        }
        return new ForwardDispatcher(runner, sagas, interval, lease, drain, capacity);
    }
}
