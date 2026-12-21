package com.example.orderworkflow.inventory.repository;

import com.example.orderworkflow.inventory.service.InventoryException;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Local identity only. Authority and the outcome belong to the winning owner transaction. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class InventoryClosureBindings {
    public record Binding(String closureId, UUID closureIntentId, UUID closureCommandId,
            UUID originalIntentId, UUID originalCommandId, String orderId, String operation,
            String resourceId, String originalKey, String closureKey, String originalHash,
            String closureHash, String hashVersion) {}

    private final JdbcTemplate jdbc;

    public InventoryClosureBindings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Call after authentication. Every independently unique identity must resolve to the same row. */
    public boolean matchesExisting(Binding requested) {
        var rows = jdbc.query("""
                SELECT closure_id, closure_intent_id, closure_command_id, original_intent_id,
                       original_command_id, order_id, operation, resource_id, original_key, closure_key,
                       original_payload_hash, closure_request_hash, hash_schema_version
                FROM inventory_closure_bindings
                WHERE closure_id = ? OR closure_intent_id = ? OR closure_command_id = ?
                   OR original_intent_id = ? OR original_command_id = ? OR closure_key = ?
                """, (rs, n) -> new Binding(rs.getString("closure_id"),
                        rs.getObject("closure_intent_id", UUID.class), rs.getObject("closure_command_id", UUID.class),
                        rs.getObject("original_intent_id", UUID.class), rs.getObject("original_command_id", UUID.class),
                        rs.getString("order_id"), rs.getString("operation"), rs.getString("resource_id"),
                        rs.getString("original_key"), rs.getString("closure_key"), rs.getString("original_payload_hash"),
                        rs.getString("closure_request_hash"), rs.getString("hash_schema_version")),
                requested.closureId(), requested.closureIntentId(), requested.closureCommandId(),
                requested.originalIntentId(), requested.originalCommandId(), requested.closureKey());
        if (rows.isEmpty()) return false;
        if (rows.size() != 1 || !rows.get(0).equals(requested)) {
            throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Closure binding mismatch");
        }
        return true;
    }

    /** Persist with the decision after ACCEPTED while holding the common Order guard. */
    public void bindAccepted(Binding binding) {
        jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id = ? FOR UPDATE",
                String.class, binding.orderId());
        if (matchesExisting(binding)) return;

        var historicalMatches = jdbc.queryForList("""
                SELECT closure_id = ? AND idempotency_key = ? AND order_id = ? AND operation = ?
                       AND resource_id = ? AND intent_id = ? AND command_id = ?
                       AND command_payload_hash = ? AND closure_request_hash = ? AS same_identity
                FROM inventory_closure_journal
                WHERE closure_id = ? OR idempotency_key = ? OR intent_id = ? OR command_id = ?
                """, Boolean.class, binding.closureId(), binding.closureKey(), binding.orderId(),
                binding.operation(), binding.resourceId(), binding.originalIntentId(), binding.originalCommandId(),
                binding.originalHash(), binding.closureHash(), binding.closureId(), binding.closureKey(),
                binding.originalIntentId(), binding.originalCommandId());
        if (historicalMatches.contains(false)) {
            throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Historical Closure identity mismatch");
        }
        if (!historicalMatches.isEmpty()) {
            throw new InventoryException(503, "SERVICE_UNAVAILABLE", "Historical Closure has no authenticated binding");
        }
        jdbc.update("""
                INSERT INTO inventory_closure_bindings
                    (closure_id, closure_intent_id, closure_command_id, original_intent_id, original_command_id,
                     order_id, operation, resource_id, original_key, closure_key, original_payload_hash,
                     closure_request_hash, hash_schema_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, binding.closureId(), binding.closureIntentId(), binding.closureCommandId(),
                binding.originalIntentId(), binding.originalCommandId(), binding.orderId(), binding.operation(),
                binding.resourceId(), binding.originalKey(), binding.closureKey(), binding.originalHash(),
                binding.closureHash(), binding.hashVersion());
        if (!matchesExisting(binding)) {
            throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Closure binding mismatch");
        }
    }
}
