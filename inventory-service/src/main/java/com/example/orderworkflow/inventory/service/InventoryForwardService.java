package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.api.InventoryContractResponses;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryClosures;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Fence;
import com.example.orderworkflow.inventory.service.InventoryCommitService.CommitResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InventoryForwardService {
    private final InventoryRepository repository;
    private final InventoryOperations operations;
    private final InventoryClosures closures;
    private final InventoryJournalProofs proofs;
    private final InventoryService inventory;
    private final InventoryCommitService commits;
    private final OrderGateClient gate;
    private final ObjectMapper json;
    private final long lockTimeoutMs;

    public InventoryForwardService(InventoryRepository repository, InventoryOperations operations,
            InventoryJournalProofs proofs, InventoryService inventory, InventoryCommitService commits,
            OrderGateClient gate, ObjectMapper json, InventoryClosures closures,
            @Value("${INVENTORY_FORWARD_LOCK_TIMEOUT_MS:1500}") long lockTimeoutMs) {
        if (lockTimeoutMs < 1 || lockTimeoutMs > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Inventory forward lock timeout must be a positive PostgreSQL interval");
        }
        this.repository = repository;
        this.closures = closures;
        this.operations = operations;
        this.proofs = proofs;
        this.inventory = inventory;
        this.commits = commits;
        this.gate = gate;
        this.json = json;
        this.lockTimeoutMs = lockTimeoutMs;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public JsonNode reserve(ForwardInventoryEnvelope.Reserve command) {
        var identity = command.identity();
        var replay = operations.replayForwardReserve(identity, command.legacyHash());
        if (replay.isPresent()) return replay.get();

        repository.setLocalLockTimeout(lockTimeoutMs);
        repository.lockOrder(identity.orderId());
        // Recheck after the guard lock in case a competing transaction committed this command.
        replay = operations.replayForwardReserve(identity, command.legacyHash());
        if (replay.isPresent()) return replay.get();
        closures.requireOpen(identity, command.fence().generation());
        if (repository.payloadHash(identity.orderId()).isPresent()) {
            throw new InventoryException(409, "RESERVE_HISTORY_UNAVAILABLE",
                    "Original Reserve response is unavailable; query the Reservation instead");
        }

        var request = command.request();
        var items = request.items();
        String rejection = inventory.lockReserveStock(request, items);
        authorize(identity, command.fence(), OrderGateClient.Operation.RESERVE);
        inventory.allocateReserveStock(request, items, rejection);
        var result = repository.insert(request, identity.key(), identity.hash(), items, rejection,
                command.fence().generation());
        var response = InventoryContractResponses.reserve(result);
        operations.save(identity, command.fence().generation(), null, null, response.status(), response.reasonCode(),
                response);
        JsonNode snapshot = json.valueToTree(response);
        proofs.saveNormal(identity, snapshot, command.fence().correlationId());
        return snapshot;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CommitResult commit(ForwardInventoryEnvelope.Commit command) {
        var identity = command.identity();
        var replay = operations.replay(identity, CommitResult.class);
        if (replay.isPresent()) return replay.get();

        repository.setLocalLockTimeout(lockTimeoutMs);
        var fence = command.fence();
        var domain = new InventoryCommitService.Command(identity.orderId(), identity.reservationId(),
                identity.commandId(), fence.correlationId(), identity.intentId(), fence.claimToken().toString(),
                fence.generation(), identity.hash(), identity.key());
        return commits.commitLocked(domain, command.commitId(), identity,
                () -> authorize(identity, fence, OrderGateClient.Operation.COMMIT),
                result -> proofs.saveNormal(identity,
                        json.createObjectNode().put("commitId", result.commitId()), fence.correlationId()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public JsonNode release(ForwardInventoryEnvelope.Release command,
            boolean releaseEnabled) {
        var identity = command.identity();
        var fence = command.fence();

        var replay = operations.replay(identity, JsonNode.class);
        if (replay.isPresent()) return replay.get();

        if (!releaseEnabled) {
            throw new InventoryException(409, "GATE_DENIED",
                    "Canonical Release is disabled");
        }

        repository.setLocalLockTimeout(lockTimeoutMs);
        repository.lockOrder(identity.orderId());

        // Serialize against Reserve, Commit and other Release transactions.
        replay = operations.replay(identity, JsonNode.class);
        if (replay.isPresent()) return replay.get();

        var reservation = repository.byId(identity.reservationId())
                .orElseThrow(() -> new InventoryException(
                        404, "RESERVATION_NOT_FOUND", "Reservation is not yet known"));

        if (!identity.orderId().equals(reservation.orderId())) {
            throw new InventoryException(409, "RESERVATION_ORDER_MISMATCH",
                    "Reservation belongs to another Order");
        }

        var locked = repository.lockReservation(
                identity.orderId(), identity.reservationId())
                .orElseThrow(() -> new InventoryException(
                        404, "RESERVATION_NOT_FOUND", "Reservation is not yet known"));

        if (!reservation.status().equals(locked.status())
                || !reservation.storeId().equals(locked.storeId())) {
            throw new InventoryException(409, "RESERVATION_STATE_CHANGED",
                    "Reservation changed before lock admission");
        }

        if ("RESERVED".equals(locked.status())) {
            repository.lockReservationStock(
                    identity.reservationId(), locked.storeId());
        }

        if ("COMMITTED".equals(reservation.status())) {
            throw new InventoryException(409, "RESERVATION_COMMITTED",
                    "Committed stock requires Undo Commit");
        }

        if (!"RESERVED".equals(reservation.status())
                && !"RELEASED".equals(reservation.status())) {
            throw new InventoryException(409, "RESERVATION_NOT_RESERVED",
                    "Reservation cannot be released");
        }

        java.time.Instant releasedAt = null;
        if ("RELEASED".equals(reservation.status())) {
            releasedAt = repository.releasedAt(identity.reservationId());
            if (releasedAt == null) {
                throw new InventoryException(409, "RELEASE_HISTORY_UNAVAILABLE",
                        "Original release timestamp cannot be verified");
            }
        }

        // A new journal/effect requires fresh compensation authority.
        authorize(identity, fence, OrderGateClient.Operation.RELEASE);

        if ("RESERVED".equals(reservation.status())) {
            releasedAt = repository.release(reservation);
        }

        repository.cancelOrder(identity.orderId());

        var response = new InventoryContractResponses.ReleaseResponse(
                identity.reservationId(), identity.orderId(), "RELEASED", releasedAt);

        JsonNode snapshot = json.valueToTree(response);

        operations.save(identity, fence.generation(),
                null, null, "RELEASED", snapshot);

        proofs.saveNormal(identity, snapshot, fence.correlationId());

        return snapshot;
    }

    private void authorize(CommandIdentity identity, Fence fence, OrderGateClient.Operation operation) {
        proofs.requireDeliveryCorrelation(fence.correlationId());
        gate.requireAccepted(new OrderGateClient.Invocation(UUID.randomUUID(), identity.orderId(),
                UUID.fromString(identity.intentId()), operation, UUID.fromString(identity.commandId()),
                UUID.randomUUID().toString(), identity.hash(), fence.claimToken(), fence.generation()),
                fence.correlationId());
    }
}
