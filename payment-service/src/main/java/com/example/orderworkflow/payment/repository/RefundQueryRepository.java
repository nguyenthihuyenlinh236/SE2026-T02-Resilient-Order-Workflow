package com.example.orderworkflow.payment.repository;

import static com.example.orderworkflow.payment.api.PaymentDtos.IDENTIFIER_PATTERN;

import com.example.orderworkflow.payment.service.PaymentException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RefundQueryRepository {
    private static final Pattern IDENTIFIER = Pattern.compile(IDENTIFIER_PATTERN);
    private static final Pattern KEY = Pattern.compile("[!-~]{1,512}");
    private static final String SNAPSHOT = """
            SELECT r.refund_id, a.payment_id, o.order_id, r.status, r.idempotency_key,
                   r.amount, r.currency, r.reason, r.created_at,
                   CASE WHEN r.status = 'SUCCEEDED' THEN r.completed_at END AS refunded_at
            FROM refund_obligations r
            JOIN payment_obligations o ON o.obligation_id = r.obligation_id
            JOIN payment_attempts a ON a.obligation_id = r.obligation_id
                AND a.attempt_id = r.successful_attempt_id
            """;

    private final JdbcTemplate jdbc;

    public RefundQueryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Snapshot(String refundId, String paymentId, String orderId, String status,
            String idempotencyKey, String amount, String currency, String reason,
            Instant createdAt, Instant refundedAt) {}

    public Snapshot findByRefundId(String refundId) {
        if (refundId == null || !IDENTIFIER.matcher(refundId).matches()) {
            throw new PaymentException(400, "INVALID_IDENTIFIER", "Refund identifier is invalid");
        }
        return lookup(SNAPSHOT + " WHERE r.refund_id = ?", refundId);
    }

    public Snapshot findByKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new PaymentException(400, "INVALID_IDEMPOTENCY_KEY", "Refund query key is invalid");
        }
        return lookup(SNAPSHOT + " WHERE r.idempotency_key = ?", key);
    }

    private Snapshot lookup(String sql, String identity) {
        return jdbc.query(sql, (rs, row) -> {
            Timestamp refundedAt = rs.getTimestamp("refunded_at");
            return new Snapshot(rs.getString("refund_id"), rs.getString("payment_id"),
                    rs.getString("order_id"), rs.getString("status"), rs.getString("idempotency_key"),
                    rs.getBigDecimal("amount").toPlainString(), rs.getString("currency"), rs.getString("reason"),
                    rs.getTimestamp("created_at").toInstant(), refundedAt == null ? null : refundedAt.toInstant());
        }, identity).stream().findFirst()
                .orElseThrow(() -> new PaymentException(404, "REFUND_NOT_FOUND", "Refund was not found"));
    }
}
