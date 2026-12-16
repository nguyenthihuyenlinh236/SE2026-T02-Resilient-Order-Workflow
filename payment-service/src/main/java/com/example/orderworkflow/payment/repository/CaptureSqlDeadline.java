package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.service.PaymentException;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;

/** Applies only while the synchronous experimental Capture transaction is running. */
public final class CaptureSqlDeadline {
    private static final ThreadLocal<Supplier<Duration>> REMAINING = new ThreadLocal<>();

    private CaptureSqlDeadline() {}

    public static <T> T within(Supplier<Duration> remaining, Supplier<T> transaction) {
        REMAINING.set(remaining);
        try {
            return transaction.get();
        } finally {
            REMAINING.remove();
        }
    }

    static void apply(JdbcTemplate jdbc) {
        var remaining = REMAINING.get();
        if (remaining == null) return;

        long millis = remaining.get().toMillis();
        if (millis < 1) {
            throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Capture deadline expired");
        }
        String limit = millis + "ms";
        jdbc.queryForList("SELECT set_config('lock_timeout', ?, true), set_config('statement_timeout', ?, true)",
                limit, limit);
        remaining.get();
    }
}
