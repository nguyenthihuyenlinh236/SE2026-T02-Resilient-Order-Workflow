package com.example.orderworkflow.payment.repository;

import static com.example.orderworkflow.payment.api.PaymentDtos.IDENTIFIER_PATTERN;

import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class CanonicalCaptureReplayRepository {
    private static final Pattern IDENTIFIER = Pattern.compile(IDENTIFIER_PATTERN);
    private static final Pattern KEY = Pattern.compile("[!-~]{1,512}");
    private static final String BINDINGS = """
            SELECT a.payment_id, o.order_id, o.obligation_id, a.attempt_id, a.command_id, a.intent_id,
                   a.idempotency_key, a.payload_hash, a.hash_schema_version, o.amount, o.currency, a.status,
                   a.reason_code, a.created_at, o.owner_principal_id
            FROM payment_obligations o
            JOIN mock_accounts m ON m.account_id = o.account_id AND m.principal_id = o.owner_principal_id
                AND m.currency = o.currency
            JOIN payment_attempts a ON a.obligation_id = o.obligation_id
            WHERE o.status = 'ACTIVE'
            """;
    private static final String OWNER = " AND o.owner_principal_id = ?";

    private record Binding(String paymentId, String orderId, UUID obligationId, UUID attemptId,
            UUID commandId, UUID intentId, String key, String hash, String hashVersion,
            BigDecimal amount, String currency, String status, String reasonCode, Instant createdAt,
            String principalId) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    private JdbcTemplate captureJdbc() {
        CaptureSqlDeadline.apply(jdbc);
        return jdbc;
    }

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

    /** An authenticated Order caller may replay only an existing, locally bound Capture. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<JsonNode> replayForAuthenticatedOrder(CanonicalCaptureCommand command) {
        var matched = findBinding(" AND o.obligation_id = ? AND a.attempt_id = ?",
                command.obligationId(), command.attemptId());
        if (matched.isEmpty()) return Optional.empty();
        var binding = matched.get();
        if (!binding.principalId().equals(command.ownerPrincipalId())) throw notFound();
        return replayBound(command, binding);
    }

    /** Dynamic replay must belong to the exact persisted demo session. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<JsonNode> replayForDemo(
            CanonicalCaptureCommand command,
            UUID sessionId, String principalId, int maxAttempts) {

        if (sessionId == null || principalId == null
                || !principalId.equals(command.ownerPrincipalId())
                || maxAttempts < 1 || maxAttempts > 100) {
            throw notFound();
        }

        var matched = findBinding(
                " AND o.obligation_id = ? AND a.attempt_id = ?",
                command.obligationId(), command.attemptId());

        if (matched.isEmpty()) return Optional.empty();

        var binding = matched.orElseThrow();

        if (!binding.principalId().equals(principalId)) {
            throw notFound();
        }

        var replay = replayBound(command, binding);

        Boolean admitted = captureJdbc().queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM payment_demo_capture_admissions a
                    JOIN payment_demo_sessions s
                      ON s.session_id = a.session_id
                     AND s.principal_id = a.principal_id
                     AND s.max_attempts = a.max_attempts
                    JOIN operation_journal j
                      ON j.journal_id = a.journal_id
                     AND j.operation = a.operation
                     AND j.command_id = a.command_id
                     AND j.intent_id = a.intent_id
                     AND j.request_hash = a.payload_hash
                    WHERE s.singleton = TRUE
                      AND a.session_id = ?
                      AND a.principal_id = ?
                      AND a.max_attempts = ?
                      AND a.admission_slot BETWEEN 1 AND s.max_attempts
                      AND a.order_id = ?
                      AND a.obligation_id = ?
                      AND a.attempt_id = ?
                      AND a.command_id = ?
                      AND a.intent_id = ?
                      AND a.payload_hash = ?
                      AND a.operation = 'CAPTURE'
                      AND j.owner_service = 'payment-service'
                      AND j.idempotency_key = ?
                      AND j.hash_schema_version = 'canonical-v1'
                )
                """, Boolean.class,
                sessionId, principalId, maxAttempts,
                command.orderId(), command.obligationId(),
                command.attemptId(), command.commandId(),
                command.intentId(), command.payloadHash(),
                command.idempotencyKey());

        if (!Boolean.TRUE.equals(admitted) || replay.isEmpty()) {
            throw new PaymentException(409, "GATE_DENIED",
                    "Capture does not belong to the active demo admission");
        }

        return replay;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode queryByPaymentId(String paymentId, String verifiedPrincipalId) {
        if (paymentId == null || !IDENTIFIER.matcher(paymentId).matches()) {
            throw new PaymentException(400, "INVALID_IDENTIFIER", "paymentId is invalid");
        }
        return query(" AND a.payment_id = ?", paymentId, verifiedPrincipalId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode queryByIdempotencyKey(String key, String verifiedPrincipalId) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new PaymentException(400, "VALIDATION_ERROR", "Capture query key is invalid");
        }
        return query(" AND a.idempotency_key = ?", key, verifiedPrincipalId);
    }

    /** For the authenticated Order query route, the account/Obligation join supplies the stored binding. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<JsonNode> queryByPaymentIdForAuthenticatedOrder(String paymentId) {
        if (paymentId == null || !IDENTIFIER.matcher(paymentId).matches()) {
            throw new PaymentException(400, "INVALID_IDENTIFIER", "paymentId is invalid");
        }
        return querySnapshot(" AND a.payment_id = ?", paymentId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<JsonNode> queryByKeyForAuthenticatedOrder(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new PaymentException(400, "INVALID_IDEMPOTENCY_KEY", "Capture query key is invalid");
        }
        return querySnapshot(" AND a.idempotency_key = ?", key);
    }

    private JsonNode query(String predicate, String value, String verifiedPrincipalId) {
        if (verifiedPrincipalId == null || !IDENTIFIER.matcher(verifiedPrincipalId).matches()) throw notFound();
        return querySnapshot(OWNER + predicate, verifiedPrincipalId, value)
                .orElseThrow(CanonicalCaptureReplayRepository::notFound);
    }

    private Optional<JsonNode> querySnapshot(String predicate, Object... parameters) {
        return findBinding(predicate, parameters)
                .filter(attempt -> "canonical-v1".equals(attempt.hashVersion()))
                .map(this::snapshot);
    }

    private JsonNode snapshot(Binding binding) {
        if (isFinal(binding)) return finalSnapshot(binding);
        return json.createObjectNode()
                .put("paymentId", binding.paymentId()).put("orderId", binding.orderId())
                .put("obligationId", binding.obligationId().toString()).put("attemptId", binding.attemptId().toString())
                .put("commandId", binding.commandId().toString()).put("status", binding.status())
                .put("reasonCode", binding.reasonCode()).put("retryable", false).putNull("debitEvidence")
                .put("amount", binding.amount().toPlainString()).put("currency", binding.currency())
                .put("createdAt", binding.createdAt().toString()).putNull("capturedAt").put("idempotencyKey", binding.key());
    }

    private Optional<JsonNode> lookup(CanonicalCaptureCommand command, String verifiedPrincipalId, boolean requireBinding) {
        if (verifiedPrincipalId == null || !verifiedPrincipalId.equals(command.ownerPrincipalId())) {
            throw notFound();
        }
        var matched = findBinding(OWNER + " AND o.order_id = ? AND o.obligation_id = ? AND a.attempt_id = ?",
                verifiedPrincipalId, command.orderId(), command.obligationId(), command.attemptId());
        if (matched.isEmpty()) {
            if (requireBinding) throw notFound();
            return Optional.empty();
        }
        return replayBound(command, matched.get());
    }

    private Optional<JsonNode> replayBound(CanonicalCaptureCommand command, Binding binding) {
        if (!binding.orderId().equals(command.orderId()) || !binding.commandId().equals(command.commandId())
                || !binding.intentId().equals(command.intentId())
                || !binding.key().equals(command.idempotencyKey()) || !binding.hash().equals(command.payloadHash())
                || !"canonical-v1".equals(binding.hashVersion())
                || binding.amount().compareTo(new BigDecimal(command.amount())) != 0
                || !binding.currency().equals(command.currency())) {
            throw conflict();
        }
        return isFinal(binding) ? Optional.of(finalSnapshot(binding)) : Optional.empty();
    }

    private Optional<Binding> findBinding(String predicate, Object... parameters) {
        // Predicates are fixed SQL fragments from the repository methods above.
        return captureJdbc().query(BINDINGS + predicate, (rs, row) -> new Binding(rs.getString("payment_id"),
                rs.getString("order_id"), rs.getObject("obligation_id", UUID.class),
                rs.getObject("attempt_id", UUID.class), rs.getObject("command_id", UUID.class),
                rs.getObject("intent_id", UUID.class), rs.getString("idempotency_key"), rs.getString("payload_hash"),
                rs.getString("hash_schema_version"), rs.getBigDecimal("amount"), rs.getString("currency"),
                rs.getString("status"), rs.getString("reason_code"), rs.getTimestamp("created_at").toInstant(),
                rs.getString("owner_principal_id")),
                parameters).stream().findFirst();
    }

    private static boolean isFinal(Binding binding) {
        return "SUCCEEDED".equals(binding.status()) || "FAILED".equals(binding.status());
    }

    private JsonNode finalSnapshot(Binding binding) {
        var snapshot = captureJdbc().query("""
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
        }, binding.key()).stream().findFirst();
        return snapshot.orElseThrow(() ->
                new PaymentException(503, "SERVICE_UNAVAILABLE", "Final Capture snapshot unavailable"));
    }

    private static PaymentException notFound() {
        return new PaymentException(404, "PAYMENT_NOT_FOUND", "Payment Capture was not found");
    }

    private static PaymentException conflict() {
        return new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Capture identity conflicts with the stored command");
    }
}
