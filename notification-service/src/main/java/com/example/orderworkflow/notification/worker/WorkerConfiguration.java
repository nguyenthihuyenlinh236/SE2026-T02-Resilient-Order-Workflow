package com.example.orderworkflow.notification.worker;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@Profile("(demo | test) & !production & !prod")
@ConditionalOnProperty(name = "notification.worker.enabled", havingValue = "true")
@EnableConfigurationProperties(WorkerConfiguration.Settings.class)
@EnableScheduling
class WorkerConfiguration {
    @ConfigurationProperties("notification.worker")
    record Settings(
            Duration pollInterval,
            Duration lease,
            @DefaultValue("10") int batch,
            @DefaultValue({"1s", "2s", "4s", "8s", "16s", "32s", "60s"}) List<Duration> backoff,
            @DefaultValue("60s") Duration backgroundInterval) {
    }

    @Bean
    WorkerRepository workerRepository(JdbcClient jdbc) {
        return new WorkerRepository(jdbc);
    }

    @Bean
    NotificationProvider workerProvider(JdbcClient jdbc) {
        return new ReceiptNotificationProvider(jdbc);
    }

    @Bean
    NotificationTaskWorker notificationTaskWorker(WorkerRepository repository, NotificationProvider provider,
                                                  Settings settings) {
        if (settings.lease() == null || settings.lease().compareTo(Duration.ofMillis(1)) < 0
                || settings.pollInterval() == null || settings.pollInterval().compareTo(Duration.ofMillis(1)) < 0
                || settings.batch() < 1) {
            throw new IllegalArgumentException("Explicit positive worker lease, interval and batch are required");
        }
        return new NotificationTaskWorker(repository, provider,
                new WorkerRetryPolicy(settings.backoff(), settings.backgroundInterval()),
                settings.lease(), settings.batch());
    }
}
