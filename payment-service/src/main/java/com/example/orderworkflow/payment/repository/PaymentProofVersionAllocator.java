package com.example.orderworkflow.payment.repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Shared version allocation for Payment proof streams.
 * The caller must hold the matching Obligation lock through commit.
 */
final class PaymentProofVersionAllocator {

    private PaymentProofVersionAllocator() {}

    static BigInteger next(
            JdbcTemplate jdbc,
            UUID intentId,
            UUID commandId,
            UUID attemptId,
            String mismatchMessage) {

        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Proof allocation requires a transaction");
        }

        var prior = jdbc.queryForList("""
                SELECT intent_id, command_id, attempt_id, resource_version
                FROM payment_proof_versions
                WHERE intent_id = ? OR attempt_id = ?
                ORDER BY resource_version DESC
                """, intentId, attemptId);

        for (var row : prior) {
            if (!intentId.equals(row.get("intent_id"))
                    || !commandId.equals(row.get("command_id"))
                    || !attemptId.equals(row.get("attempt_id"))) {
                throw new IllegalStateException(mismatchMessage);
            }
        }

        return prior.isEmpty() ? BigInteger.ONE
                : ((BigDecimal) prior.get(0).get("resource_version"))
                        .toBigIntegerExact().add(BigInteger.ONE);
    }
}
