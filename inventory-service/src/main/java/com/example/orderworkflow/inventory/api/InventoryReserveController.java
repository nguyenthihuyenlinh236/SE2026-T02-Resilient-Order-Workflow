package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.api.InventoryDtos.Reservation;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InventoryReserveController {
    private final InventoryService service;

    public InventoryReserveController(InventoryService service) {
        this.service = service;
    }

    @PostMapping("/api/v1/inventory/reservations")
    public Reservation replayLegacy(@Valid @RequestBody ReserveRequest request,
            @RequestHeader("Idempotency-Key") String key) {
        return service.replayLegacyReserve(request, key);
    }

    @PostMapping("/internal/v1/reservations")
    public void reserve(@RequestBody byte[] body, @RequestHeader("X-Command-Id") String command,
            @RequestHeader("X-Correlation-Id") String correlation, @RequestHeader("Idempotency-Key") String key) {
        ForwardInventoryEnvelope.validateReserve(body, command, correlation, key);
        throw new InventoryException(503, "SERVICE_UNAVAILABLE", "Forward Reserve is unavailable");
    }

    @PostMapping("/internal/v1/reservations/{reservationId}/commit")
    public void commit(@PathVariable String reservationId, @RequestBody byte[] body,
            @RequestHeader("X-Command-Id") String command, @RequestHeader("X-Correlation-Id") String correlation,
            @RequestHeader("Idempotency-Key") String key) {
        ForwardInventoryEnvelope.validateCommit(body, command, correlation, key, reservationId);
        throw new InventoryException(503, "SERVICE_UNAVAILABLE", "Forward Commit is unavailable");
    }
}
