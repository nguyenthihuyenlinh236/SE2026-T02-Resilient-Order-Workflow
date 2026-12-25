package com.example.orderworkflow.order;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.JdbcTemplate;

/** Isolated demo only. Read committed Payment balance. */
final class DemoBalanceReader {

    record Balance(BigDecimal amount, String currency) {}

    static Optional<Balance> read(
            boolean enabled,
            JdbcTemplate verifiedPayment,
            InteractivePaymentSession session,
            BooleanSupplier activeOwner) {

        if (!enabled || verifiedPayment == null
                || session == null || activeOwner == null) {
            return Optional.empty();
        }

        try {
            if (!activeOwner.getAsBoolean()) {
                return Optional.empty();
            }

            var rows = verifiedPayment.query("""
                    SELECT a.balance AS amount, a.currency
                    FROM mock_accounts a
                    JOIN payment_demo_sessions s
                      ON s.principal_id = a.principal_id
                    WHERE s.session_id = ?
                      AND s.principal_id = ?
                      AND s.max_attempts = ?
                      AND s.singleton = TRUE
                    """,
                    (rs, i) -> new Balance(
                            rs.getBigDecimal("amount"),
                            rs.getString("currency")),
                    session.sessionId(),
                    session.principalId(),
                    session.maxAttempts());

            if (rows.size() != 1
                    || !activeOwner.getAsBoolean()) {
                return Optional.empty();
            }

            var row = rows.get(0);

            if (row.amount() == null
                    || !"VND".equals(row.currency())) {
                return Optional.empty();
            }

            return Optional.of(row);

        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private DemoBalanceReader() {}
}
