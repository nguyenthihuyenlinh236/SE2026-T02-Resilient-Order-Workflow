package com.example.orderworkflow.inventory.repository;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.orderworkflow.inventory.api.InventoryContractResponses;
import com.example.orderworkflow.inventory.api.InventoryDtos.OperationResult;
import com.example.orderworkflow.inventory.api.InventoryDtos.ForwardOperationResult;
import com.example.orderworkflow.inventory.api.InventoryDtos.Reservation;
import com.example.orderworkflow.inventory.service.InventoryException;

@Repository
public class InventoryOperations {
    private static final Pattern CANONICAL_UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    public record CommandIdentity(String operation, String orderId, String reservationId, String commandId,
            String intentId, String key, String hash, String hashVersion) {}

    private record Snapshot(CommandIdentity identity, String payload) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public InventoryOperations(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public <T> Optional<T> replay(String key, String operation, String hash, Class<T> type) {
        var rows = jdbc.query("SELECT operation, payload_hash, response_payload::text FROM inventory_operations WHERE idempotency_key = ?",
                (rs, row) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, key);
        if (rows.isEmpty()) { return Optional.empty(); }
        var saved = rows.get(0);
        if (!saved[0].equals(operation) || !saved[1].equals(hash)) {
            throw new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Key was used with a different payload");
        }
        try { return Optional.of(mapper.readValue(saved[2], type)); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Invalid persisted command response", e); }
    }

    public <T> Optional<T> replayVerifiedLegacyReserve(String key, String hash, Class<T> type) {
        return snapshot(key).map(saved -> {
            verifyLegacyReserve(saved.identity(), hash);
            return readSnapshot(saved, type);
        });
    }

    public <T> Optional<T> replayHistoricalLifecycle(String key, String operation, String orderId, String hash,
            Class<T> type) {
        return snapshot(key).map(saved -> {
            var stored = saved.identity();
            if (!operation.equals(stored.operation()) || !orderId.equals(stored.orderId())
                    || stored.commandId() != null || stored.intentId() != null || !hash.equals(stored.hash())
                    || (stored.hashVersion() != null
                        && !("CANCEL".equals(operation) && "legacy-cancel-v1".equals(stored.hashVersion())))) {
                throw commandConflict();
            }
            return readSnapshot(saved, type);
        });
    }

    public Optional<JsonNode> replayForwardReserve(CommandIdentity command, String legacyHash) {
        return snapshot(command.key()).map(saved -> {
            var stored = saved.identity();
            if (stored.commandId() != null) {
                return replayCanonical(command, saved, JsonNode.class);
            }
            if (!command.orderId().equals(stored.orderId())
                    || (stored.reservationId() != null && !command.reservationId().equals(stored.reservationId()))) {
                throw commandConflict();
            }
            verifyLegacyReserve(stored, legacyHash);
            var legacy = readSnapshot(saved, Reservation.class);
            if (!command.orderId().equals(legacy.orderId()) || !command.reservationId().equals(legacy.reservationId())
                    || !command.key().equals(legacy.reserveKey())) {
                throw commandConflict();
            }
            return mapper.valueToTree(InventoryContractResponses.reserve(legacy));
        });
    }

    private static void verifyLegacyReserve(CommandIdentity stored, String hash) {
        if (!"RESERVE".equals(stored.operation()) || stored.commandId() != null || stored.intentId() != null) {
            throw commandConflict();
        }
        if (!"legacy-reserve-v1".equals(stored.hashVersion())) {
            throw new InventoryException(409, "RESERVE_HISTORY_UNAVAILABLE",
                    "The stored Reserve hash version cannot be verified");
        }
        if (!hash.equals(stored.hash())) {
            throw commandConflict();
        }
    }

    public void save(String orderId, String key, String operation, String hash, Object response) {
        try {
            jdbc.update("INSERT INTO inventory_operations(idempotency_key, order_id, operation, payload_hash, response_code, response_payload) "
                            + "VALUES (?, ?, ?, ?, 200, CAST(? AS jsonb))",
                    key, orderId, operation, hash, mapper.writeValueAsString(response));
        } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot persist command response", e); }
    }

    public <T> Optional<T> replay(CommandIdentity command, Class<T> type) {
        return snapshot(command.key()).map(saved -> replayCanonical(command, saved, type));
    }

    private Optional<Snapshot> snapshot(String key) {
        return jdbc.query("""
                SELECT operation, order_id, reservation_id, command_id, intent_id, payload_hash,
                    hash_schema_version, response_payload::text
                FROM inventory_operations WHERE idempotency_key = ?
                """, (rs, row) -> {
            var stored = new CommandIdentity(rs.getString("operation"), rs.getString("order_id"),
                    rs.getString("reservation_id"), rs.getString("command_id"), rs.getString("intent_id"),
                    key, rs.getString("payload_hash"), rs.getString("hash_schema_version"));
            return new Snapshot(stored, rs.getString("response_payload"));
        }, key).stream().findFirst();
    }

    private <T> T replayCanonical(CommandIdentity command, Snapshot saved, Class<T> type) {
        if (!command.equals(saved.identity())) {
            throw commandConflict();
        }
        return readSnapshot(saved, type);
    }

    private <T> T readSnapshot(Snapshot saved, Class<T> type) {
        try {
            return mapper.readValue(saved.payload(), type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid persisted command response", e);
        }
    }

    public void save(CommandIdentity command, long generation, String commitId, String undoId, String status,
            Object response) {
        save(command, generation, commitId, undoId, status, null, response);
    }

    public void save(CommandIdentity command, long generation, String commitId, String undoId, String status,
            String reasonCode, Object response) {
        try {
            int inserted = jdbc.update("""
                    INSERT INTO inventory_operations
                        (idempotency_key, order_id, operation, reservation_id, command_id, intent_id, generation,
                         payload_hash, hash_schema_version, status, commit_id, undo_id, reason_code, response_code, response_payload)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 200, CAST(? AS jsonb))
                    ON CONFLICT DO NOTHING
                    """, command.key(), command.orderId(), command.operation(), command.reservationId(),
                    command.commandId(), command.intentId(), generation, command.hash(), command.hashVersion(),
                    status, commitId, undoId, reasonCode, mapper.writeValueAsString(response));
            if (inserted != 1) {
                throw commandConflict();
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot persist command response", e);
        }
    }

    private static InventoryException commandConflict() {
        return new InventoryException(409, "IDEMPOTENCY_KEY_CONFLICT", "Key or command identity conflicts with the journal");
    }

    public Optional<OperationResult> find(String key) {
        return jdbc.query("""
                SELECT operation, idempotency_key, response_code, response_payload, completed_at
                FROM inventory_operations
                WHERE idempotency_key = ? AND command_id IS NULL AND operation IN ('RESERVE', 'RELEASE', 'CANCEL')
                """, (rs, row) -> {
            try {
                return new OperationResult(rs.getString("operation"), rs.getString("idempotency_key"),
                        rs.getInt("response_code"), mapper.readTree(rs.getString("response_payload")),
                        rs.getTimestamp("completed_at").toInstant());
            } catch (JsonProcessingException e) { throw new IllegalStateException("Invalid persisted response", e); }
        }, key).stream().findFirst();
    }

    public Optional<ForwardOperationResult> findForwardById(UUID operationId) {
        return findForward("operation_id", operationId);
    }

    public Optional<ForwardOperationResult> findForwardByKey(String key) {
        return findForward("idempotency_key", key);
    }

    private Optional<ForwardOperationResult> findForward(String column, Object value) {
        // Only the fixed, indexed selectors above can supply the column name.
        return jdbc.query("""
                SELECT operation_id, operation, command_id, intent_id, order_id, reservation_id, status,
                       reason_code, response_payload::text, completed_at
                FROM inventory_operations
                WHERE operation IN ('RESERVE', 'COMMIT', 'RELEASE') AND hash_schema_version = 'canonical-v1'
                  AND command_id IS NOT NULL AND intent_id IS NOT NULL
                  AND reservation_id IS NOT NULL AND status IS NOT NULL AND
                """ + column + " = ?", (rs, row) -> {
            try {
                return new ForwardOperationResult(rs.getString("operation_id"), rs.getString("operation"),
                        rs.getString("command_id"), rs.getString("intent_id"), rs.getString("order_id"),
                        rs.getString("reservation_id"), rs.getString("status"), rs.getString("reason_code"),
                        mapper.readTree(rs.getString("response_payload")), rs.getTimestamp("completed_at").toInstant());
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid persisted Forward response", e);
            }
        }, value).stream().filter(result -> CANONICAL_UUID.matcher(result.commandId()).matches()
                && CANONICAL_UUID.matcher(result.intentId()).matches()).findFirst();
    }
}
