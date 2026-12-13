package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PaymentAttemptAuthorization {
    private static final String VERSION = "attempt-request-v1";
    private final SagaPersistenceRepository persistence;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public PaymentAttemptAuthorization(SagaPersistenceRepository persistence, JdbcTemplate jdbc, ObjectMapper json) {
        this.persistence = persistence;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public ObjectNode authorize(OrderPrincipal principal, String orderId, String key,
            String method, String consentReference) {
        if (principal == null) throw new OrderException(401, "UNAUTHENTICATED", "Authentication required");
        if (!principal.roles().contains("CUSTOMER")) throw denied();
        if (key == null || !key.matches("[!-~]{1,512}") || !"MOCK_BALANCE".equals(method)
                || consentReference == null || consentReference.isBlank() || consentReference.length() > 128) {
            throw new OrderException(400, "VALIDATION_ERROR", "Invalid payment attempt request");
        }

        String owner = principal.principalId();
        var saga = persistence.lock(orderId)
                .orElseThrow(() -> new OrderException(404, "ORDER_NOT_FOUND", "Order was not found"));
        var order = jdbc.query("""
                SELECT owner_principal_id,payment_method,payment_consent_reference,expire_at,
                    total_amount,currency FROM orders o WHERE order_id=?
                  AND EXISTS (SELECT 1 FROM users u WHERE u.principal_id=o.owner_principal_id
                    AND u.status='ACTIVE' AND 'CUSTOMER'=ANY(u.roles))
                """, (rs, n) -> new OrderFacts(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getTimestamp(4), rs.getBigDecimal(5).toPlainString(), rs.getString(6)), orderId).stream().findFirst().orElseThrow(PaymentAttemptAuthorization::denied);
        if (!owner.equals(order.owner())) throw denied();

        String hash = CanonicalJson.sha256(json.createObjectNode().put("operation", "PAYMENT_ATTEMPT")
                .put("orderId", orderId).put("paymentMethod", method).put("consentReference", consentReference));
        var replay = jdbc.query("""
                SELECT request_hash,response_payload FROM order_payment_attempt_requests
                WHERE owner_principal_id=? AND order_id=? AND idempotency_key=?
                """, (rs, n) -> {
                    if (!hash.equals(rs.getString(1))) {
                        throw new OrderException(409, "IDEMPOTENCY_KEY_CONFLICT", "Request key is already in use");
                    }
                    try {
                        return CanonicalJson.object(json, rs.getBytes(2));
                    } catch (java.io.IOException invalid) {
                        throw new IllegalStateException("Invalid stored payment attempt response", invalid);
                    }
                }, owner, orderId, key);
        if (!replay.isEmpty()) return replay.get(0);

        if (!consentReference.equals(order.consentReference()) || !"MOCK_ACCOUNT".equals(order.method())) {
            throw denied();
        }
        if (!order.expiry().after(saga.now())) {
            throw new OrderException(410, "ORDER_EXPIRED", "Order has expired");
        }
        var current = persistence.findCurrentAttempt(orderId).orElseThrow(PaymentAttemptAuthorization::ineligible);
        if (!"FAILED".equals(current.status()) || current.attemptId() == null) throw ineligible();
        var ordinal = persistence.eligibleOrdinal(orderId, current.obligationId(), current.attemptId(), saga.now())
                .orElseThrow(PaymentAttemptAuthorization::ineligible);

        UUID attempt = UUID.randomUUID();
        var intent = captureIntent(json, orderId, current.obligationId(), attempt, owner, order.amount(), order.currency());
        persistence.persistCaptureAttempt(orderId, saga, current.obligationId(), attempt, intent, ordinal);
        var snapshot = json.createObjectNode().put("orderId", orderId)
                .put("obligationId", current.obligationId().toString()).put("attemptId", attempt.toString())
                .put("commandId", intent.commandId().toString()).put("status", "NOT_STARTED").putNull("reasonCode")
                .put("amount", order.amount()).put("currency", order.currency())
                .put("acceptedAt", saga.now().toInstant().toString());
        jdbc.update("""
                INSERT INTO order_payment_attempt_requests(owner_principal_id,order_id,idempotency_key,
                    obligation_id,attempt_id,request_hash,hash_schema_version,response_status,response_payload,accepted_at)
                VALUES (?,?,?,?,?,?,?,202,CAST(? AS jsonb),?)
                """, owner, orderId, key, current.obligationId(), attempt, hash, VERSION, snapshot.toString(), saga.now());
        return snapshot;
    }

    static SagaPersistenceRepository.Intent captureIntent(ObjectMapper json, String orderId, UUID obligation,
            UUID attempt, String owner, String amount, String currency) {
        UUID intent = UUID.randomUUID();
        UUID command = UUID.randomUUID();
        var business = json.createObjectNode().put("operation", "CAPTURE").put("orderId", orderId)
                .put("obligationId", obligation.toString()).put("attemptId", attempt.toString())
                .put("ownerPrincipalId", owner).put("amount", amount).put("currency", currency)
                .put("intentId", intent.toString()).put("commandId", command.toString());
        return new SagaPersistenceRepository.Intent(intent, "CAPTURE", command,
                "payment:capture:" + obligation + ":" + attempt + ":v1", CanonicalJson.encode(business),
                CanonicalJson.sha256(business), "canonical-v1");
    }

    private static OrderException denied() {
        return new OrderException(403, "ORDER_ACCESS_DENIED", "Access denied");
    }

    private static OrderException ineligible() {
        return new OrderException(409, "ATTEMPT_ALREADY_OPEN", "Payment attempt cannot be authorized");
    }

    private record OrderFacts(String owner, String method, String consentReference, Timestamp expiry,
            String amount, String currency) { }
}
