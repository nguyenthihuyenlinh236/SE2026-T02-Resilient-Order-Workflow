package com.example.orderworkflow.inventory.repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.util.HexFormat;
import java.util.Optional;
import com.example.orderworkflow.inventory.InventoryClosureProjection;
import com.example.orderworkflow.inventory.service.OrderGateClient.AcceptedDecision;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class InventoryJournalProofs {
    private static final ObjectMapper CANONICAL_JSON = new ObjectMapper(JsonFactory.builder()
            .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build());
    private static final Pattern DELIVERY_CORRELATION = Pattern.compile("[!-~]{1,128}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    private final JdbcTemplate jdbc;
    private final boolean fixtureEnqueueEnabled;

    public InventoryJournalProofs(JdbcTemplate jdbc,
            @Value("${inventory.evidence-delivery.fixture-enqueue-enabled:false}") boolean fixtureEnqueueEnabled) {
        this.jdbc = jdbc;
        this.fixtureEnqueueEnabled = fixtureEnqueueEnabled;
    }

    public void requireDeliveryCorrelation(String correlationId) {
        if (fixtureEnqueueEnabled && !DELIVERY_CORRELATION.matcher(correlationId).matches()) {
            throw new InventoryException(400, "VALIDATION_ERROR", "Correlation ID is outside the delivery fixture scope");
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveNormal(CommandIdentity identity, JsonNode result, String correlationId) {
        var intentId = UUID.fromString(identity.intentId());
        var commandId = UUID.fromString(identity.commandId());
        if (!intentId.toString().equals(identity.intentId()) || !commandId.toString().equals(identity.commandId())
                || !"canonical-v1".equals(identity.hashVersion())) {
            throw new IllegalStateException("Owner proof requires canonical command identity");
        }
        boolean cancel = "CANCEL".equals(identity.operation());
        if (cancel) {
            // The caller holds this guard before observing the Reservation. Re-lock for allocation.
            jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id = ? FOR UPDATE",
                    String.class, identity.orderId());
        }
        var journal = jdbc.queryForMap("""
                SELECT operation_id, completed_at, status, reason_code FROM inventory_operations
                WHERE idempotency_key = ? AND intent_id = ? AND command_id = ? AND operation = ?
                  AND order_id = ? AND reservation_id IS NOT DISTINCT FROM ?
                  AND payload_hash = ? AND hash_schema_version = ?
                """, identity.key(), identity.intentId(), identity.commandId(), identity.operation(),
                identity.orderId(), identity.reservationId(), identity.hash(), identity.hashVersion());

        // The forward effect holds the Order guard through this insert and transaction commit.
        var version = nextVersion(intentId, commandId, identity.operation(), resourceId(identity));
        var evidenceId = UUID.randomUUID().toString();
        var observedAt = (Timestamp) journal.get("completed_at");
        var evidence = evidenceFields(identity, (String) journal.get("status"), (String) journal.get("reason_code"),
                evidenceId, version, observedAt);
        jdbc.update("""
                INSERT INTO inventory_journal_proof_history
                    (operation_id, intent_id, command_id, operation, reservation_id, cancel_order_id, resource_version,
                     evidence_id, observed_at, evidence_hash, result)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, journal.get("operation_id"), intentId, commandId, identity.operation(), identity.reservationId(),
                cancel ? identity.orderId() : null, version, evidenceId, observedAt, evidenceHash(evidence), result.toString());
        if (fixtureEnqueueEnabled) {
            jdbc.update("""
                    INSERT INTO inventory_evidence_delivery
                        (operation_id, correlation_id, state, next_action, next_attempt_at)
                    VALUES (?, ?, 'PENDING', 'POST', clock_timestamp())
                    """, journal.get("operation_id"), correlationId);
        }
    }

    /** A historical CANCEL can have no Reservation even when one exists today. */
    public Optional<JsonNode> replayCancel(CommandIdentity id) {
        var rows = jdbc.query("""
                SELECT j.*, p.evidence_id, p.resource_version, p.observed_at, p.evidence_hash,
                       v.evidence_id AS registered
                FROM inventory_operations j
                LEFT JOIN inventory_journal_proof_history p ON p.operation_id=j.operation_id
                  AND p.operation=j.operation AND p.intent_id::text=j.intent_id AND p.command_id::text=j.command_id
                  AND p.cancel_order_id=j.order_id AND p.reservation_id IS NOT DISTINCT FROM j.reservation_id
                  AND p.observed_at=j.completed_at
                  AND p.result->'reservationStatus'=j.response_payload->'reservationStatus'
                  AND j.response_payload->'reservationId'=coalesce(to_jsonb(j.reservation_id),'null'::jsonb)
                LEFT JOIN inventory_proof_versions v ON v.evidence_id=p.evidence_id
                  AND v.resource_version=p.resource_version AND v.operation=p.operation
                  AND v.resource_id=p.cancel_order_id AND v.intent_id=p.intent_id AND v.command_id=p.command_id
                WHERE j.idempotency_key=? OR j.intent_id=? OR j.command_id=?
                """, (rs, n) -> {
            if (!"CANCEL".equals(rs.getString("operation")) || !id.orderId().equals(rs.getString("order_id"))
                    || !id.key().equals(rs.getString("idempotency_key")) || !id.hash().equals(rs.getString("payload_hash"))
                    || !id.intentId().equals(rs.getString("intent_id")) || !id.commandId().equals(rs.getString("command_id"))
                    || !"canonical-v1".equals(rs.getString("hash_schema_version"))) {
                throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Cancel identity conflict");
            }
            if (rs.getString("registered") == null || !"CANCELLATION_RECORDED".equals(rs.getString("status"))
                    || rs.getString("reason_code") != null) throw incompleteCancel();
            var fields = evidenceFields(id, rs.getString("status"), null, rs.getString("evidence_id"),
                    rs.getBigDecimal("resource_version"), rs.getTimestamp("observed_at"));
            if (!evidenceHash(fields).equals(rs.getString("evidence_hash"))) throw incompleteCancel();
            try {
                var snapshot = CANONICAL_JSON.readTree(rs.getString("response_payload"));
                if (snapshot.size() != 6 || !id.orderId().equals(snapshot.path("orderId").textValue())
                        || !id.key().equals(snapshot.path("idempotencyKey").textValue())
                        || !"CANCELLATION_RECORDED".equals(snapshot.path("status").textValue())
                        || !snapshot.path("cancelledAt").asText().endsWith("Z")) throw incompleteCancel();
                java.time.Instant.parse(snapshot.get("cancelledAt").textValue());
                return snapshot;
            } catch (JsonProcessingException | java.time.format.DateTimeParseException e) {
                throw incompleteCancel();
            }
        }, id.key(), id.intentId(), id.commandId());
        return rows.stream().findFirst();
    }

    private static InventoryException incompleteCancel() {
        return new InventoryException(503, "SERVICE_UNAVAILABLE", "Incomplete Cancel history");
    }

    private static String resourceId(CommandIdentity observed) {
        return "CANCEL".equals(observed.operation()) ? observed.orderId() : observed.reservationId();
    }

    /** Both proof writers hold the original Order guard until commit. */
    private BigDecimal nextVersion(UUID intentId, UUID commandId, String operation, String resourceId) {
        var stream = jdbc.queryForMap("""
                SELECT bool_and(intent_id = ? AND command_id = ? AND operation = ? AND resource_id = ?) AS matches,
                       coalesce(max(resource_version), 0) + 1 AS next_version
                FROM inventory_proof_versions
                WHERE (operation = ? AND resource_id = ?) OR intent_id = ?
                """, intentId, commandId, operation, resourceId, operation, resourceId, intentId);
        if (Boolean.FALSE.equals(stream.get("matches"))) {
            throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Proof stream belongs to another command");
        }
        return (BigDecimal) stream.get("next_version");
    }

    /** Append after the journal mutation under the same guard as the Gate call. */
    @Transactional(propagation = Propagation.MANDATORY)
    public JsonNode saveClosureProof(Binding binding, AcceptedDecision accepted) {
        jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id = ? FOR UPDATE",
                String.class, binding.orderId());
        if (!new InventoryClosureBindings(jdbc).matchesExisting(binding)) {
            throw new IllegalStateException("Missing authenticated Closure binding");
        }
        var original = new CommandIdentity(binding.operation(), binding.orderId(), binding.resourceId(),
                binding.originalCommandId().toString(), binding.originalIntentId().toString(), binding.originalKey(),
                binding.originalHash(), binding.hashVersion());
        var observed = new InventoryClosures(jdbc).find(binding.closureId(), original, binding.closureHash())
                .orElseThrow(() -> new IllegalStateException("Missing Closure journal"));
        if (observed.closure().generation() != accepted.generation()) {
            throw new IllegalStateException("Closure decision generation mismatch");
        }
        var version = nextVersion(binding.originalIntentId(), binding.originalCommandId(), binding.operation(),
                binding.resourceId());
        var evidenceId = UUID.randomUUID().toString();
        var observedAt = jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
        JsonNode proof;
        try {
            proof = new InventoryClosureProjection(original, evidenceId, version.toBigIntegerExact(), observedAt)
                    .closure(observed);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid Closure proof", e);
        }
        jdbc.update("""
                INSERT INTO inventory_closure_proof_versions
                    (closure_id, resource_version, evidence_id, invocation_id, target_transaction_id,
                     decision_id, decided_at, generation, snapshot)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, binding.closureId(), version, evidenceId, accepted.invocationId(), accepted.targetTransactionId(),
                accepted.decisionId(), Timestamp.from(accepted.decidedAt()), accepted.generation(), proof.toString());
        return proof;
    }

    @Transactional(readOnly = true, timeout = 2)
    public Optional<JsonNode> findExact(UUID intentId, BigInteger version, String operation, UUID commandId) {
        var closure = jdbc.queryForList("""
                SELECT p.snapshot::text FROM inventory_closure_proof_versions p
                JOIN inventory_closure_bindings b USING (closure_id)
                WHERE b.original_intent_id = ? AND p.resource_version = ?
                  AND b.operation = ? AND b.original_command_id = ?
                """, String.class, intentId, new BigDecimal(version), operation, commandId);
        if (closure.isEmpty()) return findNormal(intentId, version, operation, commandId);
        try {
            return Optional.of(CANONICAL_JSON.readTree(closure.get(0)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid persisted Closure proof", e);
        }
    }

    @Transactional(readOnly = true, timeout = 2)
    public Optional<JsonNode> findNormal(UUID intentId, BigInteger resourceVersion, String operation, UUID commandId) {
        return readProof(" AND p.intent_id = ? AND p.resource_version = ? AND p.operation = ? AND p.command_id = ?",
                false, intentId, new BigDecimal(resourceVersion), operation, commandId);
    }

    @Transactional(readOnly = true, timeout = 1)
    public Optional<JsonNode> findDeliveryEnvelope(Claim claim) {
        return readProof("""
                AND p.operation_id = ? AND EXISTS (
                    SELECT 1 FROM inventory_evidence_delivery d WHERE d.operation_id = p.operation_id
                      AND d.state = 'IN_FLIGHT' AND d.claim_token = ? AND d.lease_until > clock_timestamp()
                      AND d.next_action = ?
                )
                """, true, claim.operationId(), claim.token(), claim.action().name());
    }

    private Optional<JsonNode> readProof(String predicate, boolean delivery, Object... parameters) {
        return jdbc.query("""
                SELECT p.evidence_id, p.resource_version, p.observed_at, p.evidence_hash, p.result::text,
                       p.operation, p.command_id, p.intent_id,
                       j.order_id, j.reservation_id, j.status, j.reason_code, j.payload_hash,
                       j.idempotency_key, j.hash_schema_version
                FROM inventory_journal_proof_history p
                JOIN inventory_operations j ON j.operation_id = p.operation_id
                 AND j.intent_id = p.intent_id::text AND j.command_id = p.command_id::text
                 AND j.operation = p.operation AND j.reservation_id IS NOT DISTINCT FROM p.reservation_id
                WHERE j.hash_schema_version = 'canonical-v1'
                  AND (p.operation <> 'CANCEL' OR (
                    p.cancel_order_id = j.order_id
                    AND p.observed_at = j.completed_at
                    AND p.result->'reservationStatus' = j.response_payload->'reservationStatus'
                    AND j.response_payload->'reservationId' =
                        COALESCE(to_jsonb(j.reservation_id), 'null'::jsonb)
                    AND j.response_payload->>'orderId' = j.order_id
                    AND j.response_payload->>'idempotencyKey' = j.idempotency_key
                    AND j.response_payload->>'status' = j.status
                    AND j.generation > 0
                    AND EXISTS (
                        SELECT 1 FROM inventory_proof_versions v
                        WHERE v.evidence_id = p.evidence_id
                          AND v.resource_version = p.resource_version
                          AND v.intent_id = p.intent_id
                          AND v.command_id = p.command_id
                          AND v.operation = p.operation
                          AND v.resource_id = j.order_id
                    )
                  ))
                """ + predicate, (row, number) -> {
            var identity = new CommandIdentity(row.getString("operation"), row.getString("order_id"),
                    row.getString("reservation_id"), row.getString("command_id"), row.getString("intent_id"),
                    row.getString("idempotency_key"), row.getString("payload_hash"),
                    row.getString("hash_schema_version"));
            var fields = evidenceFields(identity, row.getString("status"), row.getString("reason_code"),
                    row.getString("evidence_id"), row.getBigDecimal("resource_version"), row.getTimestamp("observed_at"));
            var proof = CANONICAL_JSON.createObjectNode();
            fields.forEach((name, value) -> proof.set(name, CANONICAL_JSON.valueToTree(value)));
            String storedHash = row.getString("evidence_hash");
            proof.put("evidenceHash", storedHash);
            boolean cancel = "CANCEL".equals(identity.operation());
            if (delivery || cancel) {
                String expectedKey = switch (identity.operation()) {
                    case "RESERVE" -> "reserve:" + identity.orderId() + ":v1";
                    case "COMMIT" -> "inventory:commit:" + identity.orderId() + ":" + identity.reservationId() + ":v1";
                    case "RELEASE" -> "inventory:release:" + identity.orderId() + ":" + identity.reservationId() + ":v1";
                    case "CANCEL" -> "inventory:cancel:" + identity.orderId() + ":v1";
                    default -> "";
                };
                String status = row.getString("status");
                boolean validStatus = switch (identity.operation()) {
                    case "RESERVE" -> "RESERVED".equals(status) || "REJECTED".equals(status);
                    case "COMMIT" -> "COMMITTED".equals(status);
                    case "RELEASE" -> "RELEASED".equals(status);
                    case "CANCEL" -> "CANCELLATION_RECORDED".equals(status)
                            && row.getString("reason_code") == null;
                    default -> false;
                };
                boolean valid = validStatus && expectedKey.equals(identity.key())
                        && HASH.matcher(identity.hash()).matches()
                        && IDENTIFIER.matcher(row.getString("evidence_id")).matches()
                        && evidenceHash(fields).equals(storedHash);
                if (!valid) return null;
                if (cancel && !validCancelResult(identity, row.getString("result"))) return null;
                if (delivery) return (JsonNode) proof;
            }
            proof.put("commandKey", identity.key());
            try {
                proof.set("result", CANONICAL_JSON.readTree(row.getString("result")));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid persisted Inventory proof result", e);
            }
            proof.putNull("closure");
            proof.putNull("tombstone");
            return (JsonNode) proof;
        }, parameters).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    private static boolean validCancelResult(CommandIdentity identity, String payload) {
        if (payload == null) return false;
        try {
            var result = CANONICAL_JSON.readTree(payload);
            if (result == null || !result.isObject() || result.size() != 1) {
                return false;
            }
            String status = result.path("reservationStatus").textValue();
            if (identity.reservationId() == null) {
                return "NOT_CREATED".equals(status);
            }
            return IDENTIFIER.matcher(identity.reservationId()).matches()
                    && ("RELEASED".equals(status) || "REJECTED".equals(status));
        } catch (JsonProcessingException invalid) {
            return false;
        }
    }

    private static TreeMap<String, Object> evidenceFields(CommandIdentity identity, String status, String reasonCode,
            String evidenceId, BigDecimal version, Timestamp observedAt) {
        var evidence = new TreeMap<String, Object>();
        evidence.put("evidenceId", evidenceId);
        evidence.put("sourceService", "inventory-service");
        evidence.put("orderId", identity.orderId());
        evidence.put("intentId", identity.intentId());
        evidence.put("operation", identity.operation());
        evidence.put("commandId", identity.commandId());
        evidence.put("attemptId", null);
        evidence.put("resourceId", resourceId(identity));
        evidence.put("status", status);
        evidence.put("reasonCode", reasonCode);
        evidence.put("amount", null);
        evidence.put("currency", null);
        evidence.put("resourceVersion", version.toBigIntegerExact());
        evidence.put("observedAt", observedAt.toInstant().toString());
        evidence.put("commandPayloadHash", identity.hash());
        return evidence;
    }

    private static String evidenceHash(TreeMap<String, Object> evidence) {
        try {
            byte[] canonical = CANONICAL_JSON.writeValueAsString(evidence).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash Inventory evidence", e);
        }
    }
}
