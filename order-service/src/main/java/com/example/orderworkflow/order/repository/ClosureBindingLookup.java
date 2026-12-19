package com.example.orderworkflow.order.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Historical identity comparison in one Order DB snapshot. Not a Spring bean or an
 * authorization check. Only the locked Gate can evaluate current dispatch and fencing.
 */
final class ClosureBindingLookup {
    record Target(String closureId, String orderId, UUID intentId, String operation, UUID commandId,
            UUID attemptId, UUID obligationId, String resourceId, String ownerPrincipalId, String payloadHash) {
        @Override public String toString() { return "ClosureTarget[redacted]"; }
    }

    record Binding(UUID closureIntentId, UUID closureCommandId, String destination, String closureKey,
            String closureRequestHash, Target original) {
        @Override public String toString() { return "ClosureBinding[redacted]"; }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    ClosureBindingLookup(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<Binding> match(Binding expected) {
        if (expected == null || expected.original() == null) return Optional.empty();
        Target t = expected.original();
        if (t.closureId() == null || !t.closureId().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                || t.operation() == null || t.commandId() == null || t.intentId() == null
                || t.intentId().equals(expected.closureIntentId())
                || t.commandId().equals(expected.closureCommandId())) return Optional.empty();

        String owner = switch (t.operation()) {
            case "CAPTURE" -> "payment-service";
            case "RESERVE", "COMMIT", "CANCEL" -> "inventory-service";
            default -> null;
        };
        if (owner == null || !owner.equals(expected.destination())) return Optional.empty();
        String scope = t.attemptId() == null ? t.resourceId() : t.attemptId().toString();
        if (scope == null || !scope.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) return Optional.empty();
        String key = "closure:" + owner + ":" + t.operation() + ":" + t.commandId() + ":" + scope + ":v1";

        // API14 §13.4 stable body including explicit nulls, never the live lease credentials.
        // Gate's C.payload_hash is the original hash, not this separate request digest.
        var body = json.valueToTree(t);
        if (!key.equals(expected.closureKey()) || body.size() != 10
                || !CanonicalJson.sha256(body).equals(expected.closureRequestHash())) return Optional.empty();

        // Compare the whole stable body both to C and to O's independently joined scope.
        // A second candidate is a conflict even if it has a different idempotency key.
        var originals = jdbc.queryForList("""
                SELECT i.request_payload::text
                  FROM saga_intents c
                  JOIN saga_intents i ON i.saga_id=c.saga_id
                  JOIN sagas s ON s.saga_id=i.saga_id
                  JOIN orders o ON o.order_id=s.order_id
                  LEFT JOIN payment_attempts a ON a.intent_id=i.intent_id
                  LEFT JOIN payment_obligations p ON p.obligation_id=a.obligation_id AND p.order_id=o.order_id
                 WHERE c.intent_id=? AND c.command_id=? AND c.operation='CLOSURE'
                   AND c.idempotency_key=? AND c.request_payload=?::jsonb
                   AND i.intent_id=? AND i.command_id=? AND i.operation=?
                   AND c.payload_hash=i.payload_hash AND i.payload_hash=?
                   AND c.hash_schema_version='canonical-v1' AND i.hash_schema_version='canonical-v1'
                   AND i.status='DISPATCH_AUTHORIZED' AND i.dispatch_generation IS NOT NULL
                   AND c.status='DISPATCH_AUTHORIZED' AND c.dispatch_generation IS NOT NULL
                   AND c.request_payload=jsonb_build_object(
                       'closureId',c.request_payload->'closureId','orderId',o.order_id,
                       'intentId',i.intent_id,'commandId',i.command_id,'operation',i.operation,
                       'payloadHash',i.payload_hash,'attemptId',a.attempt_id,'obligationId',p.obligation_id,
                       'ownerPrincipalId',p.owner_principal_id,
                       'resourceId',CASE WHEN i.operation='CANCEL' THEN o.order_id
                                         WHEN i.operation IN ('RESERVE','COMMIT') THEN o.reservation_id END)
                   AND (i.operation='CAPTURE' AND i.payment_attempt_id=a.attempt_id
                        AND (c.payment_attempt_id IS NULL OR c.payment_attempt_id=a.attempt_id)
                        AND p.owner_principal_id=o.owner_principal_id AND o.consent_status='VERIFIED'
                        AND a.command_id=i.command_id AND a.idempotency_key=i.idempotency_key
                        AND a.payload_hash=i.payload_hash AND a.hash_schema_version=i.hash_schema_version
                        AND a.amount=o.total_amount AND a.currency=o.currency
                     OR i.operation IN ('RESERVE','COMMIT','CANCEL') AND a.attempt_id IS NULL
                        AND c.payment_attempt_id IS NULL AND i.payment_attempt_id IS NULL)
                   AND NOT EXISTS (
                       SELECT 1 FROM saga_intents other
                        WHERE other.operation='CLOSURE' AND other.intent_id<>c.intent_id
                          AND (other.command_id=c.command_id
                            OR other.request_payload->>'closureId'=c.request_payload->>'closureId'
                            OR other.request_payload->>'intentId'=i.intent_id::text
                            OR other.request_payload->>'commandId'=i.command_id::text))
                """, String.class, expected.closureIntentId(), expected.closureCommandId(), key,
                CanonicalJson.encode(body), t.intentId(), t.commandId(), t.operation(), t.payloadHash());
        return originals.size() == 1 && originalMatches(originals.get(0), t)
                ? Optional.of(expected) : Optional.empty();
    }

    private boolean originalMatches(String stored, Target t) {
        try {
            var payload = json.readTree(stored);
            if (!t.operation().equals(payload.path("operation").textValue())
                    || !t.orderId().equals(payload.path("orderId").textValue())
                    || !t.intentId().toString().equals(payload.path("intentId").textValue())) return false;
            if ("CANCEL".equals(t.operation())) {
                // OrderStateRepository hashes the ordered Cancel tuple, not the request object.
                if (payload.size() != 5 || !payload.path("reason").isTextual()
                        || !t.commandId().toString().equals(payload.path("commandId").textValue())) return false;
                var tuple = json.createArrayNode().add(t.operation()).add(t.orderId()).add(payload.get("reason"))
                        .add(t.intentId().toString()).add(t.commandId().toString());
                return t.payloadHash().equals(CanonicalJson.sha256(tuple));
            }
            if ("CAPTURE".equals(t.operation())) {
                if (!t.commandId().toString().equals(payload.path("commandId").textValue())
                        || !t.attemptId().toString().equals(payload.path("attemptId").textValue())
                        || !t.obligationId().toString().equals(payload.path("obligationId").textValue())
                        || !t.ownerPrincipalId().equals(payload.path("ownerPrincipalId").textValue())) return false;
            } else if (!t.resourceId().equals(payload.path("reservationId").textValue())) return false;
            return t.payloadHash().equals(CanonicalJson.sha256(payload));
        } catch (JsonProcessingException | IllegalArgumentException malformed) {
            return false;
        }
    }
}
