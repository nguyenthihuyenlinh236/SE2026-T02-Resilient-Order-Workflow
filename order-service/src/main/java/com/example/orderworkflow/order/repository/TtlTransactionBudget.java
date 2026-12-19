package com.example.orderworkflow.order.repository;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Opt-in for synchronous TTL work. Each independent Spring transaction has its own deadline. */
public final class TtlTransactionBudget {
    // Reserve time for the control round trip, then verify it did not consume that allowance.
    private static final long CONTROL_ALLOWANCE_MS = 100;
    private static final ThreadLocal<TtlTransactionBudget> ACTIVE = new ThreadLocal<>();
    private final Duration transactionTimeout;
    private final Duration lockTimeout;

    public TtlTransactionBudget(Duration transactionTimeout, Duration lockTimeout) {
        this.transactionTimeout = transactionTimeout;
        this.lockTimeout = lockTimeout;
    }

    public <T> T run(Supplier<T> action) {
        if (ACTIVE.get() != null || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("TTL work requires an independent transaction boundary");
        }
        ACTIVE.set(this);
        try {
            return action.get();
        } finally {
            ACTIVE.remove();
        }
    }

    static JdbcOperations scopedJdbc(JdbcTemplate ordinary) {
        var bounded = new JdbcTemplate(ordinary.getDataSource()) {
            @Override
            protected void applyStatementSettings(Statement application) throws SQLException {
                super.applyStatementSettings(application);
                ACTIVE.get().apply(this, application);
            }
        };
        return (JdbcOperations) Proxy.newProxyInstance(JdbcOperations.class.getClassLoader(),
                new Class<?>[]{JdbcOperations.class}, (proxy, method, args) -> {
                    try {
                        return method.invoke(ACTIVE.get() == null ? ordinary : bounded, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private void apply(JdbcTemplate template, Statement application) throws SQLException {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("TTL SQL requires a transaction");
        }
        var holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(template.getDataSource());
        if (holder == null || !holder.hasTimeout()) {
            throw new IllegalStateException("TTL SQL requires a timed transaction-bound connection");
        }
        var deadline = TransactionSynchronizationManager.getSynchronizations().stream()
                .filter(Deadline.class::isInstance).map(Deadline.class::cast).findFirst().orElseGet(() -> {
                    long millis = Math.min(holder.getTimeToLiveInMillis(), transactionTimeout.toMillis());
                    var created = new Deadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis));
                    TransactionSynchronizationManager.registerSynchronization(created);
                    return created;
                });
        long remaining = deadline.remainingMillis();
        long statementMillis = remaining - CONTROL_ALLOWANCE_MS;
        if (statementMillis <= 0) throw expired();
        try (var control = application.getConnection().prepareStatement(
                "SELECT set_config('statement_timeout', ?, true), set_config('lock_timeout', ?, true)")) {
            control.setQueryTimeout(1);
            control.setString(1, statementMillis + "ms");
            control.setString(2, Math.min(statementMillis, lockTimeout.toMillis()) + "ms");
            control.execute();
        }
        if (deadline.remainingMillis() < statementMillis) throw expired();
    }

    private record Deadline(long endNanos) implements TransactionSynchronization {
        long remainingMillis() {
            long millis = TimeUnit.NANOSECONDS.toMillis(endNanos - System.nanoTime());
            if (millis <= 0) throw expired();
            return millis;
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            remainingMillis();
        }
    }

    private static TransactionTimedOutException expired() {
        return new TransactionTimedOutException("TTL transaction statement budget exhausted");
    }
}
