package com.example.orderworkflow.inventory.repository;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;

import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class InventoryJournalProofs {
    private static final ObjectMapper CANONICAL_JSON = new ObjectMapper(JsonFactory.builder()
            .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build());

    private final JdbcTemplate jdbc;

    public InventoryJournalProofs(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveNormal(CommandIdentity identity, JsonNode result) {
        var intentId = UUID.fromString(identity.intentId());
        var commandId = UUID.fromString(identity.commandId());
        if (!intentId.toString().equals(identity.intentId()) || !commandId.toString().equals(identity.commandId())
                || !"canonical-v1".equals(identity.hashVersion())) {
            throw new IllegalStateException("Owner proof requires canonical command identity");
        }
        var journal = jdbc.queryForMap("""
                SELECT operation_id, completed_at, status, reason_code FROM inventory_operations
                WHERE idempotency_key = ? AND intent_id = ? AND command_id = ? AND operation = ?
                  AND order_id = ? AND reservation_id = ? AND payload_hash = ? AND hash_schema_version = ?
                """, identity.key(), identity.intentId(), identity.commandId(), identity.operation(),
                identity.orderId(), identity.reservationId(), identity.hash(), identity.hashVersion());

        // The forward effect holds the Order guard through this insert and transaction commit.
        var stream = jdbc.queryForList("""
                SELECT intent_id, command_id, resource_version FROM inventory_journal_proof_history
                WHERE operation = ? AND reservation_id = ?
                ORDER BY resource_version DESC LIMIT 1
                """, identity.operation(), identity.reservationId());
        var version = BigDecimal.ONE;
        if (!stream.isEmpty()) {
            var previous = stream.get(0);
            if (!intentId.equals(previous.get("intent_id")) || !commandId.equals(previous.get("command_id"))) {
                throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Proof stream belongs to another command");
            }
            version = ((BigDecimal) previous.get("resource_version")).add(BigDecimal.ONE);
        }
        var evidenceId = UUID.randomUUID().toString();
        var observedAt = (Timestamp) journal.get("completed_at");
        var evidence = new TreeMap<String, Object>();
        evidence.put("evidenceId", evidenceId);
        evidence.put("sourceService", "inventory-service");
        evidence.put("orderId", identity.orderId());
        evidence.put("intentId", identity.intentId());
        evidence.put("operation", identity.operation());
        evidence.put("commandId", identity.commandId());
        evidence.put("attemptId", null);
        evidence.put("resourceId", identity.reservationId());
        evidence.put("status", journal.get("status"));
        evidence.put("reasonCode", journal.get("reason_code"));
        evidence.put("amount", null);
        evidence.put("currency", null);
        evidence.put("resourceVersion", version.toBigIntegerExact());
        evidence.put("observedAt", observedAt.toInstant().toString());
        evidence.put("commandPayloadHash", identity.hash());
        jdbc.update("""
                INSERT INTO inventory_journal_proof_history
                    (operation_id, intent_id, command_id, operation, reservation_id, resource_version,
                     evidence_id, observed_at, evidence_hash, result)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, journal.get("operation_id"), intentId, commandId, identity.operation(), identity.reservationId(),
                version, evidenceId, observedAt, evidenceHash(evidence), result.toString());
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
