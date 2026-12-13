package com.example.orderworkflow.order.messaging;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("order.outbox.publisher")
record OutboxPublisherProperties(
        @DefaultValue("5s") Duration confirmTimeout,
        @DefaultValue("30s") Duration lease,
        @DefaultValue({"1s", "2s", "4s", "8s", "16s", "32s", "60s"}) List<Duration> backoff,
        @DefaultValue("60s") Duration backgroundInterval) {
}
