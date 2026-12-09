package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.api.InventoryDtos.Reservation;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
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
    public void reserve() {
        // Enable the canonical handler only after envelope verification and Gate are wired.
        throw new InventoryException(503, "SERVICE_UNAVAILABLE", "Forward Reserve is unavailable");
    }
}
