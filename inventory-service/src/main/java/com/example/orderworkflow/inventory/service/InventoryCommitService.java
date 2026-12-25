package com.example.orderworkflow.inventory.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

import com.example.orderworkflow.inventory.repository.InventoryClosures;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.repository.InventoryRepository.LockedReservation;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InventoryCommitService {
    private static final String COMMIT = "COMMIT";
    private static final String UNDO_COMMIT = "UNDO_COMMIT";
    private static final String HASH_VERSION = "canonical-v1";
    private static final ObjectMapper CANONICAL_JSON = new ObjectMapper(JsonFactory.builder()
            .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build());

    public record Command(String orderId, String reservationId, String commandId, String correlationId,
            String intentId, String claimToken, long generation, String payloadHash, String idempotencyKey) {}

    public record CommitResult(String operation, String orderId, String reservationId, String commitId,
            String status, Instant committedAt, String idempotencyKey) {}

    public record UndoResult(String operation, String orderId, String reservationId, String commitId,
            String undoId, String status, Instant undoneAt, String idempotencyKey) {}

    public interface EffectAuthority {
        // The #54 adapter checks Gate in this transaction. Undo requires a compensation
        // branch where Confirm is impossible and the Order has not been confirmed.
        void require(String operation, Command command);
    }

    private final InventoryRepository repository;
    private final InventoryOperations operations;
    private final InventoryClosures closures;
    private final Optional<EffectAuthority> authority;

    public InventoryCommitService(InventoryRepository repository, InventoryOperations operations,
            Optional<EffectAuthority> authority, InventoryClosures closures) {
        this.repository = repository;
        this.closures = closures;
        this.operations = operations;
        this.authority = authority;
    }

    @Transactional
    public CommitResult commit(Command command, String commitId) {
        var identity = identity(command, commitId, COMMIT, Map.of());
        return commitLocked(command, commitId, identity, () -> requireAuthority(COMMIT, command), result -> {});
    }

    CommitResult commitLocked(Command command, String commitId, CommandIdentity identity, Runnable requireGate,
            Consumer<CommitResult> afterJournalInsert) {
        repository.lockOrder(command.orderId());
        var replay = operations.replay(identity, CommitResult.class);
        if (replay.isPresent()) {
            return replay.get();
        }
        closures.requireOpen(identity, command.generation());
        var reservation = lockReservation(command);
        if (!"RESERVED".equals(reservation.status()) || repository.cancelled(command.orderId())) {
            throw new InventoryException(409, "RESERVATION_NOT_RESERVED", "Only an active reservation can be committed");
        }
        var items = repository.lockReservationStock(command.reservationId(), reservation.storeId());
        requireGate.run();
        Instant committedAt = repository.commitStock(command.reservationId(), reservation.storeId(), items,
                commitId, command.generation());
        var result = new CommitResult(COMMIT, command.orderId(), command.reservationId(), commitId,
                "COMMITTED", committedAt, command.idempotencyKey());
        operations.save(identity, command.generation(), commitId, null, result.status(), result);
        afterJournalInsert.accept(result);
        return result;
    }

    @Transactional
    public UndoResult undo(Command command, String commitId, String undoId, String reason) {
        Identifiers.require(undoId, "undoId");
        if (reason == null || reason.isBlank() || reason.length() > 255
                || !StandardCharsets.UTF_8.newEncoder().canEncode(reason)) {
            throw invalid("Undo reason must contain 1 to 255 characters and valid Unicode");
        }
        var identity = identity(command, commitId, UNDO_COMMIT, Map.of("undoId", undoId, "reason", reason));
        repository.lockOrder(command.orderId());
        var replay = operations.replay(identity, UndoResult.class);
        if (replay.isPresent()) {
            return replay.get();
        }
        var reservation = lockReservation(command);
        if (!"COMMITTED".equals(reservation.status()) || !commitId.equals(reservation.commitId())) {
            throw new InventoryException(409, "UNDO_NOT_ALLOWED", "Undo requires the matching committed reservation");
        }
        var items = repository.lockReservationStock(command.reservationId(), reservation.storeId());
        requireAuthority(UNDO_COMMIT, command);
        Instant undoneAt = repository.undoStock(command.reservationId(), reservation.storeId(), items,
                commitId, undoId, command.generation());
        var result = new UndoResult(UNDO_COMMIT, command.orderId(), command.reservationId(), commitId, undoId,
                "RELEASED", undoneAt, command.idempotencyKey());
        operations.save(identity, command.generation(), commitId, undoId, result.status(), result);
        return result;
    }

    private LockedReservation lockReservation(Command command) {
        var reservation = repository.lockReservation(command.orderId(), command.reservationId()).orElseThrow(() ->
                new InventoryException(404, "RESERVATION_NOT_FOUND", "No matching Reservation"));
        if (reservation.generation() != null && command.generation() < reservation.generation()) {
            throw new InventoryException(409, "STALE_GENERATION", "Reservation has a newer generation");
        }
        return reservation;
    }

    private void requireAuthority(String operation, Command command) {
        authority.orElseThrow(() ->
                new InventoryException(409, "GATE_DENIED", "Inventory effect authority is unavailable"))
                .require(operation, command);
    }

    private static CommandIdentity identity(Command command, String commitId, String operation,
            Map<String, String> extraFields) {
        if (command == null) {
            throw invalid("Command is required");
        }
        Identifiers.require(command.orderId(), "orderId");
        Identifiers.require(command.reservationId(), "reservationId");
        Identifiers.require(command.intentId(), "intentId");
        Identifiers.require(commitId, "commitId");
        if (!tracingId(command.commandId()) || !tracingId(command.correlationId())
                || command.claimToken() == null || command.claimToken().isBlank() || command.claimToken().length() > 128
                || command.generation() < 1) {
            throw invalid("Invalid command tracing or fencing metadata");
        }
        String resourceKey = command.orderId() + ":" + command.reservationId();
        String expectedKey = COMMIT.equals(operation) ? "inventory:commit:" + resourceKey + ":v1"
                : "inventory:undo-commit:" + resourceKey + ":" + commitId + ":v1";
        if (!expectedKey.equals(command.idempotencyKey())) {
            throw invalid("Idempotency key does not match operation identity");
        }
        var preimage = new TreeMap<>(extraFields);
        preimage.put("operation", operation);
        preimage.put("orderId", command.orderId());
        preimage.put("reservationId", command.reservationId());
        preimage.put("commitId", commitId);
        preimage.put("intentId", command.intentId());
        String hash = canonicalHash(preimage);
        if (!hash.equals(command.payloadHash())) {
            throw new InventoryException(400, "INVALID_PAYLOAD_HASH", "Payload hash does not match the canonical command");
        }
        return new CommandIdentity(operation, command.orderId(), command.reservationId(), command.commandId(),
                command.intentId(), expectedKey, hash, HASH_VERSION);
    }

    private static boolean tracingId(String value) {
        return value != null && value.matches("[!-~]{1,128}");
    }

    private static String canonicalHash(Map<String, String> preimage) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(CANONICAL_JSON.writeValueAsBytes(preimage)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot hash Inventory command", e);
        }
    }

    private static InventoryException invalid(String message) {
        return new InventoryException(400, "VALIDATION_ERROR", message);
    }
}
