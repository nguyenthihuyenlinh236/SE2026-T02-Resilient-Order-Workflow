package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class CanonicalCaptureReplayRepository {
    private record Binding(UUID commandId, UUID intentId, String key, String hash, String hashVersion,
            BigDecimal amount, String currency, String status) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public CanonicalCaptureReplayRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** verifiedPrincipalId must come from trusted Order authority, never from the wire body. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<JsonNode> replay(CanonicalCaptureCommand command, String verifiedPrincipalId) {
        return lookup(command, verifiedPrincipalId, true);
    }

    /** First-write lookup. A missing binding goes through preparation and its independent scope checks. */
    @Transactional(readOnly = true)
    public Optional<JsonNode> findReplay(CanonicalCaptureCommand command, String verifiedPrincipalId) {
        return lookup(command, verifiedPrincipalId, false);
    }

    private Optional<JsonNode> lookup(CanonicalCaptureCommand command, String verifiedPrincipalId, boolean requireBinding) {
        if (verifiedPrincipalId == null || !verifiedPrincipalId.equals(command.ownerPrincipalId())) {
            throw notFound();
        }
        var bindings = jdbc.query("""
                SELECT a.command_id, a.intent_id, a.idempotency_key, a.payload_hash, a.hash_schema_version,
                       o.amount, o.currency, a.status
                FROM payment_obligations o
                JOIN mock_accounts m ON m.account_id = o.account_id AND m.principal_id = o.owner_principal_id
                    AND m.currency = o.currency
                JOIN payment_attempts a ON a.obligation_id = o.obligation_id
                WHERE o.status = 'ACTIVE' AND o.order_id = ? AND o.obligation_id = ?
                    AND a.attempt_id = ? AND o.owner_principal_id = ?
                """, (rs, row) -> new Binding(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getBigDecimal(6), rs.getString(7), rs.getString(8)),
                command.orderId(), command.obligationId(), command.attemptId(), verifiedPrincipalId);
        if (bindings.isEmpty()) {
            if (requireBinding) throw notFound();
            return Optional.empty();
        }
        var binding = bindings.get(0);

        if (!binding.commandId().equals(command.commandId()) || !binding.intentId().equals(command.intentId())
                || !binding.key().equals(command.idempotencyKey()) || !binding.hash().equals(command.payloadHash())
                || !"canonical-v1".equals(binding.hashVersion())
                || binding.amount().compareTo(new BigDecimal(command.amount())) != 0
                || !binding.currency().equals(command.currency())) {
            throw conflict();
        }
        if (!"SUCCEEDED".equals(binding.status()) && !"FAILED".equals(binding.status())) {
            return Optional.empty();
        }
        var snapshot = jdbc.query("""
                SELECT command_id, intent_id, request_hash, hash_schema_version, final_status, response_snapshot::text
                FROM operation_journal
                WHERE idempotency_key = ? AND owner_service = 'payment-service' AND operation = 'CAPTURE'
                """, (rs, row) -> {
            if (!binding.commandId().equals(rs.getObject(1, UUID.class))
                    || !binding.intentId().equals(rs.getObject(2, UUID.class))
                    || !binding.hash().equals(rs.getString(3)) || !binding.hashVersion().equals(rs.getString(4))
                    || !binding.status().equals(rs.getString(5))) {
                throw conflict();
            }
            try {
                return json.readTree(rs.getString(6));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid stored Capture snapshot", e);
            }
        }, command.idempotencyKey()).stream().findFirst();
        if (snapshot.isEmpty()) {
            throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Final Capture snapshot unavailable");
        }
        return snapshot;
    }

    private static PaymentException notFound() {
        return new PaymentException(404, "PAYMENT_NOT_FOUND", "Payment Capture was not found");
    }

    private static PaymentException conflict() {
        return new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Capture identity conflicts with the stored command");
    }
}
