package com.example.orderworkflow.order.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("order.auth")
record AuthSettings(Duration absoluteTimeout, Duration rateWindow, int loginLimit, int csrfLimit,
                    int rateSources, boolean secureCookies) {
    AuthSettings {
        if (absoluteTimeout.toSeconds() < 1 || rateWindow.toSeconds() < 1
                || loginLimit < 1 || csrfLimit < 1 || rateSources < 1) {
            throw new IllegalArgumentException("Order auth settings must be positive");
        }
    }
}
