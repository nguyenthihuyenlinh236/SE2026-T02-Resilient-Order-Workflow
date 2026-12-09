package com.example.orderworkflow.inventory.repository;

import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.orderworkflow.inventory.api.InventoryDtos.OperationResult;
import com.example.orderworkflow.inventory.service.InventoryException;

@Repository
public class InventoryOperations {
    public record CommandIdentity(String operation, String orderId, String reservationId, String commandId,
            String intentId, String key, String hash, String hashVersion) {}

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
        return jdbc.query("""
                SELECT operation, command_id, hash_schema_version, payload_hash, response_payload::text
                FROM inventory_operations WHERE idempotency_key = ?
                """, (rs, row) -> {
            if (!"RESERVE".equals(rs.getString("operation")) || rs.getString("command_id") != null) {
                throw commandConflict();
            }
            if (!"legacy-reserve-v1".equals(rs.getString("hash_schema_version"))) {
                throw new InventoryException(409, "RESERVE_HISTORY_UNAVAILABLE",
                        "The stored Reserve hash version cannot be verified");
            }
            if (!hash.equals(rs.getString("payload_hash"))) {
                throw commandConflict();
            }
            try {
                return mapper.readValue(rs.getString("response_payload"), type);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid persisted Reserve response", e);
            }
        }, key).stream().findFirst();
    }

    public void save(String orderId, String key, String operation, String hash, Object response) {
        try {
            jdbc.update("INSERT INTO inventory_operations(idempotency_key, order_id, operation, payload_hash, response_code, response_payload) "
                            + "VALUES (?, ?, ?, ?, 200, CAST(? AS jsonb))",
                    key, orderId, operation, hash, mapper.writeValueAsString(response));
        } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot persist command response", e); }
    }

    public <T> Optional<T> replay(CommandIdentity command, Class<T> type) {
        return jdbc.query("""
                SELECT operation, order_id, reservation_id, command_id, intent_id, payload_hash,
                    hash_schema_version, response_payload::text
                FROM inventory_operations WHERE idempotency_key = ?
                """, (rs, row) -> {
            var stored = new CommandIdentity(rs.getString("operation"), rs.getString("order_id"),
                    rs.getString("reservation_id"), rs.getString("command_id"), rs.getString("intent_id"),
                    command.key(), rs.getString("payload_hash"), rs.getString("hash_schema_version"));
            if (!command.equals(stored)) {
                throw commandConflict();
            }
            try {
                return mapper.readValue(rs.getString("response_payload"), type);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Invalid persisted command response", e);
            }
        }, command.key()).stream().findFirst();
    }

    public void save(CommandIdentity command, long generation, String commitId, String undoId, String status,
            Object response) {
        try {
            int inserted = jdbc.update("""
                    INSERT INTO inventory_operations
                        (idempotency_key, order_id, operation, reservation_id, command_id, intent_id, generation,
                         payload_hash, hash_schema_version, status, commit_id, undo_id, response_code, response_payload)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 200, CAST(? AS jsonb))
                    ON CONFLICT DO NOTHING
                    """, command.key(), command.orderId(), command.operation(), command.reservationId(),
                    command.commandId(), command.intentId(), generation, command.hash(), command.hashVersion(),
                    status, commitId, undoId, mapper.writeValueAsString(response));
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
}
