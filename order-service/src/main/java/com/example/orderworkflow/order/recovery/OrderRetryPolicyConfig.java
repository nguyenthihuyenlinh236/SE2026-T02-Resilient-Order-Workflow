package com.example.orderworkflow.order.recovery;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Versioned timing inputs. Accelerated profiles change durations while retaining attempt limits. */
public record OrderRetryPolicyConfig(
        String version, List<Duration> sendBackoff, Duration maxJournalJitter,
        Duration reservePoll, Duration compensationRetry, Duration journalPoll,
        Duration paymentFastPoll, Duration paymentSlowPoll, Duration paymentBackgroundPoll) {

    static final int MAIN_SEND_LIMIT = 5;
    static final int FAST_QUERY_LIMIT = 12;
    static final int SLOW_QUERY_LIMIT = 18;

    public OrderRetryPolicyConfig {
        if (Objects.requireNonNull(version).isBlank()) {
            throw new IllegalArgumentException("Policy version must be present");
        }
        sendBackoff = List.copyOf(sendBackoff);
        if (sendBackoff.size() != MAIN_SEND_LIMIT - 1) {
            throw new IllegalArgumentException("Four retry delays are required for five total sends");
        }
        sendBackoff.forEach(OrderRetryPolicyConfig::requirePositive);
        if (Objects.requireNonNull(maxJournalJitter).isNegative()) {
            throw new IllegalArgumentException("Jitter bound cannot be negative");
        }
        List.of(reservePoll, compensationRetry, journalPoll, paymentFastPoll, paymentSlowPoll, paymentBackgroundPoll)
                .forEach(OrderRetryPolicyConfig::requirePositive);
    }

    public static OrderRetryPolicyConfig demo() {
        return new OrderRetryPolicyConfig("order-r1-demo-v1",
                List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8)),
                Duration.ZERO, Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(60),
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMinutes(5));
    }

    private static void requirePositive(Duration duration) {
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException("Policy durations must be positive");
        }
    }
}
