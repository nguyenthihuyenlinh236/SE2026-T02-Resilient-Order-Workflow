package com.example.orderworkflow.inventory.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.orderworkflow.inventory.api.InventoryDtos.*;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryRepository;

@Service
public class InventoryLifecycleService {
    private final InventoryRepository repository;
    private final InventoryOperations operations;

    public InventoryLifecycleService(InventoryRepository repository, InventoryOperations operations) {
        this.repository = repository;
        this.operations = operations;
    }

    @Transactional
    public ReleaseResult release(String pathId, ReleaseRequest request, String key) {
        String hash = releaseHash(pathId, request, key);
        return completeRelease(request.orderId(), pathId, key, hash);
    }

    @Transactional(readOnly = true)
    public ReleaseResult replayRelease(String pathId, ReleaseRequest request, String key) {
        String hash = releaseHash(pathId, request, key);
        return historicalRelease(request.orderId(), pathId, key, hash);
    }

    private static String releaseHash(String pathId, ReleaseRequest request, String key) {
        Identifiers.require(pathId, "reservationId");
        if (request == null || request.orderId() == null || request.reservationId() == null
                || !request.reservationId().equals(pathId)) { throw invalid("Order and matching Reservation IDs are required"); }
        Identifiers.require(request.orderId(), "orderId");
        Identifiers.require(request.reservationId(), "reservationId");
        validateReason(request.reason());
        if (!("inventory:release:" + request.orderId() + ":" + request.reservationId() + ":v1").equals(key)) {
            throw invalid("Invalid Release idempotency key");
        }
        return hash(List.of("RELEASE", request.orderId(), request.reservationId(), request.reason()));
    }

    @Transactional
    public ReleaseResult releaseInternal(String pathId, InternalReleaseRequest request, String key) {
        String hash = internalReleaseHash(pathId, request, key);
        return completeRelease(request.orderId(), pathId, key, hash);
    }

    @Transactional(readOnly = true)
    public ReleaseResult replayInternalRelease(String pathId, InternalReleaseRequest request, String key) {
        String hash = internalReleaseHash(pathId, request, key);
        return historicalRelease(request.orderId(), pathId, key, hash);
    }

    private static String internalReleaseHash(String pathId, InternalReleaseRequest request, String key) {
        Identifiers.require(pathId, "reservationId");
        if (request == null) { throw invalid("Release request is required"); }
        Identifiers.require(request.orderId(), "orderId");
        validateTrace(request.commandId(), "commandId");
        validateTrace(request.correlationId(), "correlationId");
        if (!("inventory:release:" + request.orderId() + ":" + pathId + ":v1").equals(key)) {
            throw invalid("Invalid Release idempotency key");
        }
        // The new body is hashed in full, with an explicit schema discriminator.
        // Never reinterpret an old reason-based hash as this new request.
        return hash(List.of("RELEASE_INTERNAL_V1", request.orderId(), pathId,
                request.commandId(), request.correlationId()));
    }

    private ReleaseResult historicalRelease(String orderId, String reservationId, String key, String hash) {
        var saved = operations.replayHistoricalLifecycle(key, "RELEASE", orderId, hash, ReleaseResult.class)
                .orElseThrow(InventoryLifecycleService::compensationUnavailable);
        if (!orderId.equals(saved.orderId()) || !reservationId.equals(saved.reservationId())
                || !key.equals(saved.idempotencyKey()) || !"RELEASED".equals(saved.status()) || saved.releasedAt() == null) {
            throw compensationUnavailable();
        }
        return saved;
    }

    private ReleaseResult completeRelease(String orderId, String reservationId, String key, String hash) {
        repository.lockOrder(orderId);
        var saved = operations.replay(key, "RELEASE", hash, ReleaseResult.class);
        if (saved.isPresent()) { return saved.get(); }
        var reservation = repository.byId(reservationId).orElseThrow(() ->
                new InventoryException(404, "RESERVATION_NOT_FOUND", "Reservation is not yet known; query Reserve or cancel the Order"));
        if (!reservation.orderId().equals(orderId)) {
            throw new InventoryException(409, "RESERVATION_ORDER_MISMATCH", "Reservation belongs to another Order");
        }
        rejectCommitted(reservation);
        if (reservation.status().equals("REJECTED")) {
            throw new InventoryException(409, "RESERVATION_NOT_RESERVED", "Rejected Reservation cannot be released");
        }
        Instant releasedAt = reservation.status().equals("RELEASED")
                ? repository.releasedAt(reservation.reservationId()) : repository.release(reservation);
        if (releasedAt == null) {
            throw new InventoryException(409, "RELEASE_HISTORY_UNAVAILABLE", "Legacy release timestamp cannot be verified");
        }
        repository.cancelOrder(orderId);
        var result = new ReleaseResult(orderId, reservationId, key, "RELEASED", releasedAt);
        operations.save(orderId, key, "RELEASE", hash, result);
        return result;
    }

    private static void validateTrace(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 128) {
            throw invalid(field + " must contain 1 to 128 characters");
        }
    }

    @Transactional
    public CancelResult cancel(String pathId, CancelRequest request, String key) {
        String hash = cancelHash(pathId, request, key);
        repository.lockOrder(request.orderId());
        var saved = operations.replay(key, "CANCEL", hash, CancelResult.class);
        if (saved.isPresent()) { return saved.get(); }
        return completeCancel(request.orderId(), key, hash);
    }

    @Transactional(readOnly = true)
    public CancelResult replayCancel(String pathId, CancelRequest request, String key) {
        String hash = cancelHash(pathId, request, key);
        var saved = operations.replayHistoricalLifecycle(key, "CANCEL", pathId, hash, CancelResult.class)
                .orElseThrow(InventoryLifecycleService::compensationUnavailable);
        if (!pathId.equals(saved.orderId()) || !key.equals(saved.idempotencyKey())
                || !"CANCELLATION_RECORDED".equals(saved.status()) || saved.cancelledAt() == null) {
            throw compensationUnavailable();
        }
        return saved;
    }

    private static String cancelHash(String pathId, CancelRequest request, String key) {
        Identifiers.require(pathId, "orderId");
        if (request == null || request.orderId() == null || !request.orderId().equals(pathId)) {
            throw invalid("Matching Order ID is required");
        }
        validateReason(request.reason());
        if (!("inventory:cancel:" + request.orderId() + ":v1").equals(key)) {
            throw invalid("Invalid Cancel idempotency key");
        }
        return hash(List.of("CANCEL", request.orderId(), request.reason()));
    }

    private CancelResult completeCancel(String orderId, String key, String hash) {
        var reservation = repository.byOrder(orderId);
        String status = "NOT_CREATED";
        String reservationId = null;
        if (reservation.isPresent()) {
            var found = reservation.get();
            rejectCommitted(found);
            reservationId = found.reservationId();
            status = found.status();
            if (status.equals("RESERVED")) {
                repository.release(found);
                status = "RELEASED";
            }
        }
        var cancelledAt = repository.cancelOrder(orderId);
        var result = new CancelResult(orderId, key, "CANCELLATION_RECORDED", reservationId, status, cancelledAt);
        operations.save(orderId, key, "CANCEL", hash, result);
        return result;
    }

    private static InventoryException compensationUnavailable() {
        return new InventoryException(409, "GATE_DENIED", "Compensation authority is unavailable");
    }

    private static void rejectCommitted(Reservation reservation) {
        if ("COMMITTED".equals(reservation.status())) {
            throw new InventoryException(409, "RESERVATION_COMMITTED", "Committed stock requires Undo Commit");
        }
    }

    @Transactional(readOnly = true)
    public OperationResult operation(String key) {
        if (key == null || !key.matches("[!-~]{1,512}")) {
            throw invalid("idempotencyKey must contain 1 to 512 printable ASCII characters without whitespace");
        }
        return operations.find(key).orElseThrow(() -> new InventoryException(404, "OPERATION_NOT_FOUND",
                "No completed command found; an in-flight command may still complete"));
    }

    private static void validateReason(String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 255) { throw invalid("reason must contain 1 to 255 characters"); }
    }

    private static InventoryException invalid(String message) { return new InventoryException(400, "INVALID_REQUEST", message); }

    private static String hash(List<?> payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(new ObjectMapper().writeValueAsBytes(payload)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
