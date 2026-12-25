package com.example.orderworkflow.inventory.repository;

import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.InventoryException;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Reads committed Closure facts. Only the test fixture supplies Closure decisions at this checkpoint. */
@Repository
public class InventoryClosures {
    public record Snapshot(String closureId, String status, String effectId, String reasonCode, Instant closedAt) {}

    public record Closure(String closureId, String closureKey, String closureRequestHash,
            long generation, Instant closedAt, String effectId) {}
    public record Tombstone(String intentId, String commandId, String attemptId, String resourceId,
            String commandPayloadHash, long closedGeneration) {}
    public record Observation(String operation, String intentId, String commandId, String resourceId,
            String commandPayloadHash, Snapshot snapshot, Closure closure, Tombstone tombstone) {}

    private final JdbcTemplate jdbc;

    public InventoryClosures(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Called after the second journal lookup while holding the common Order guard. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireOpen(CommandIdentity command, long generation) {
        jdbc.query("""
                SELECT j.intent_id::text, j.command_payload_hash, t.closed_generation, j.hash_schema_version
                FROM inventory_closure_tombstones t JOIN inventory_closure_journal j USING (closure_id)
                WHERE t.order_id = ? AND t.operation = ? AND t.command_id::text = ? AND t.resource_id = ?
                """, rs -> {
            if (!rs.getString(1).equals(command.intentId()) || !rs.getString(2).equals(command.hash())
                    || !"canonical-v1".equals(rs.getString(4)) || !rs.getString(4).equals(command.hashVersion())) {
                throw conflict();
            }
            if (generation <= rs.getLong(3)) {
                throw new InventoryException(409, "STALE_GENERATION", "Inventory command generation is closed");
            }
        }, command.orderId(), command.operation(), command.commandId(),
                "CANCEL".equals(command.operation()) ? command.orderId() : command.reservationId());
    }

    /** An unresolved observation is queryable, but never a final replay or a grant. */
    public Optional<Observation> find(String closureId, CommandIdentity original, String requestHash) {
        String resourceId = "CANCEL".equals(original.operation()) ? original.orderId() : original.reservationId();
        String key = "closure:inventory-service:" + original.operation() + ":" + original.commandId()
                + ":" + resourceId + ":v1";
        return jdbc.query("""
                SELECT j.*, t.closed_generation, j.response_snapshot->>'closedAt' AS snapshot_closed_at
                FROM inventory_closure_journal j LEFT JOIN inventory_closure_tombstones t USING (closure_id)
                WHERE j.closure_id = ? OR j.idempotency_key = ?
                """, (rs, row) -> {
            if (!rs.getString("closure_id").equals(closureId) || !rs.getString("idempotency_key").equals(key)
                    || !rs.getString("closure_request_hash").equals(requestHash)
                    || !rs.getString("order_id").equals(original.orderId())
                    || !rs.getString("intent_id").equals(original.intentId())
                    || !rs.getString("command_payload_hash").equals(original.hash())
                    || !"canonical-v1".equals(rs.getString("hash_schema_version"))
                    || !"canonical-v1".equals(original.hashVersion())) {
                throw conflict();
            }
            String closed = rs.getString("snapshot_closed_at");
            var snapshot = new Snapshot(closureId, rs.getString("status"), rs.getString("effect_id"),
                    rs.getString("reason_code"), closed == null ? null : Instant.parse(closed));
            var closure = new Closure(closureId, key, requestHash, rs.getLong("generation"),
                    snapshot.closedAt(), snapshot.effectId());
            String intent = rs.getString("intent_id");
            String command = rs.getString("command_id");
            String resource = rs.getString("resource_id");
            String hash = rs.getString("command_payload_hash");
            Long fence = rs.getObject("closed_generation", Long.class);
            if ("NO_EFFECT".equals(snapshot.status()) != (fence != null)) {
                throw new IllegalStateException("Incomplete Closure fence");
            }
            return new Observation(rs.getString("operation"), intent, command, resource, hash, snapshot, closure,
                    fence == null ? null : new Tombstone(intent, command, null, resource, hash, fence));
        }, closureId, key).stream().findFirst();
    }

    private static InventoryException conflict() {
        return new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Closure binding mismatch");
    }
}
