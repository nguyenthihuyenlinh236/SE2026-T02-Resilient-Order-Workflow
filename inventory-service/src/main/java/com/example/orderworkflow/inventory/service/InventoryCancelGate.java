package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Gate boundary only. Caller performs replay, tombstone and business checks before dispatch. */
@Component
public class InventoryCancelGate {
    private final JdbcTemplate jdbc;
    private final InventoryRepository inventory;
    private final InventoryJournalProofs proofs;
    private final OrderGateClient client;

    public InventoryCancelGate(JdbcTemplate jdbc, InventoryRepository inventory,
            InventoryJournalProofs proofs, OrderGateClient client) {
        this.jdbc = jdbc;
        this.inventory = inventory;
        this.proofs = proofs;
        this.client = client;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public OrderGateClient.AcceptedDecision authorize(ForwardInventoryEnvelope.Cancel cancel) {
        var id = cancel.identity();
        String order = id.orderId();
        if (!"CANCEL".equals(id.operation()) || !"canonical-v1".equals(id.hashVersion())
                || id.reservationId() != null || !("inventory:cancel:" + order + ":v1").equals(id.key())) {
            throw new InventoryException(400, "VALIDATION_ERROR", "Invalid Cancel resource identity");
        }
        proofs.requireDeliveryCorrelation(cancel.fence().correlationId());
        // Require the existing guard. Never create an Order or Reservation for Gate admission.
        jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id=? FOR UPDATE",
                String.class, order);
        inventory.byOrder(order).ifPresent(reservation -> {
            var locked = inventory.lockReservation(order, reservation.reservationId()).orElseThrow();
            switch (locked.status()) {
                case "RESERVED" -> inventory.lockReservationStock(reservation.reservationId(), locked.storeId());
                case "REJECTED", "RELEASED" -> { }
                default -> throw new InventoryException(409, "GATE_DENIED", "Reservation cannot be cancelled");
            }
        });
        return client.sendCancel(cancel);
    }
}
