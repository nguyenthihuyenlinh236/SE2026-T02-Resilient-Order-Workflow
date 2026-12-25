package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.repository.InventoryClosures;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Cancel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class InventoryCancelService {
    private final InventoryRepository inventory;
    private final InventoryOperations operations;
    private final InventoryJournalProofs proofs;
    private final InventoryClosures closures;
    private final InventoryCancelGate gate;
    private final TransactionTemplate owner;
    private final long lockTimeout;
    private final boolean enabled;

    public InventoryCancelService(InventoryRepository inventory, InventoryOperations operations,
            InventoryJournalProofs proofs, InventoryClosures closures, InventoryCancelGate gate,
            PlatformTransactionManager manager, Environment environment,
            @Value("${INVENTORY_FORWARD_LOCK_TIMEOUT_MS:1500}") long lockTimeout,
            @Value("${INVENTORY_CANONICAL_CANCEL_ENABLED:false}") boolean optIn) {
        this.inventory = inventory;
        this.operations = operations;
        this.proofs = proofs;
        this.closures = closures;
        this.gate = gate;
        this.owner = new TransactionTemplate(manager);
        this.owner.setTimeout(10);
        this.lockTimeout = lockTimeout;
        this.enabled = fixtureEnabled(environment, optIn);
    }

    static boolean fixtureEnabled(Environment environment, boolean optIn) {
        var profiles = environment.getActiveProfiles();
        return optIn && profiles.length == 1 && "inventory-cancel-it".equals(profiles[0]);
    }

    public JsonNode cancel(Cancel command) {
        var id = command.identity();
        var saved = proofs.replayCancel(id);
        if (saved.isPresent()) return saved.get();
        if (!enabled) throw new InventoryException(409, "GATE_DENIED", "Canonical Cancel is disabled");
        try {
            return owner.execute(tx -> executeLocked(command));
        } catch (DuplicateKeyException duplicate) {
            // A competing binding may have won. Never retry the effect or reuse its Gate.
            return proofs.replayCancel(id).orElseThrow(() -> duplicate);
        } catch (InventoryException conflict) {
            if (!"IDEMPOTENCY_KEY_CONFLICT".equals(conflict.code())) throw conflict;
            return proofs.replayCancel(id).orElseThrow(() -> conflict);
        }
    }

    private JsonNode executeLocked(Cancel command) {
        var id = command.identity();
        inventory.setLocalLockTimeout(lockTimeout);
        inventory.lockOrder(id.orderId());
        var saved = proofs.replayCancel(id);
        if (saved.isPresent()) return saved.get();
        closures.requireOpen(id, command.fence().generation());

        // The common Order guard serializes Closure and normal writers. Gate locks and
        // checks the Reservation and all affected SKUs before sending a fresh invocation.
        gate.authorize(command);
        var reservation = inventory.byOrder(id.orderId()).orElse(null);
        String status = reservation == null ? "NOT_CREATED" : reservation.status();
        String reservationId = reservation == null ? null : reservation.reservationId();
        var cancelledAt = inventory.cancelOrder(id.orderId());
        if ("RESERVED".equals(status)) {
            inventory.release(reservation);
            status = "RELEASED";
        }
        var snapshot = JsonNodeFactory.instance.objectNode().put("orderId", id.orderId())
                .put("idempotencyKey", id.key()).put("status", "CANCELLATION_RECORDED")
                .put("reservationId", reservationId).put("reservationStatus", status)
                .put("cancelledAt", cancelledAt.toString());
        var observed = new CommandIdentity(id.operation(), id.orderId(), reservationId, id.commandId(),
                id.intentId(), id.key(), id.hash(), id.hashVersion());
        operations.save(observed, command.fence().generation(), null, null, "CANCELLATION_RECORDED", snapshot);
        proofs.saveNormal(observed, JsonNodeFactory.instance.objectNode().put("reservationStatus", status),
                command.fence().correlationId());
        return snapshot;
    }
}
