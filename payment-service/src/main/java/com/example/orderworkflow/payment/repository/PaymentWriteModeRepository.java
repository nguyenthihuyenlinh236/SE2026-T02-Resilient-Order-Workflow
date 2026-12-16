package com.example.orderworkflow.payment.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
public class PaymentWriteModeRepository {
    private final JdbcTemplate jdbc;

    private JdbcTemplate captureJdbc() {
        CaptureSqlDeadline.apply(jdbc);
        return jdbc;
    }

    public PaymentWriteModeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Acquire before financial locks, in the same Payment transaction as any eventual effect.
     * The shared mode lock is retained until that transaction commits or rolls back.
     */
    public void requireCanonicalWriter(String orderId) {
        requireTransaction();
        if (!"CANONICAL".equals(lockMode("FOR SHARE"))) {
            throw new IllegalStateException("Canonical payment writes are disabled");
        }
        if (Boolean.TRUE.equals(captureJdbc().queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payment_legacy_capture_guards WHERE order_id = ?)
                    OR EXISTS (SELECT 1 FROM captures WHERE order_id = ?)
                """, Boolean.class, orderId, orderId))) {
            throw new IllegalStateException("Legacy Capture requires reconciliation");
        }
    }

    /** Cutover primitive. Calling it is reserved for the later integration workflow. */
    public void cutOverToCanonical() {
        requireTransaction();
        if ("CANONICAL".equals(lockMode("FOR UPDATE"))) {
            return;
        }
        captureJdbc().update("UPDATE payment_write_mode SET mode = 'CANONICAL' WHERE singleton");
    }

    private String lockMode(String lock) {
        return captureJdbc().queryForObject("SELECT mode FROM payment_write_mode WHERE singleton " + lock, String.class);
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Payment write mode requires an active Payment transaction");
        }
    }
}
