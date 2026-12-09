package com.example.orderworkflow.inventory;

import com.example.orderworkflow.inventory.api.InventoryContractResponses;
import com.example.orderworkflow.inventory.api.InventoryDtos.Reservation;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.service.InventoryService;
import jakarta.validation.Valid;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Exercises the pre-Gate Reserve domain from historical regression fixtures. */
@TestComponent
@RestController
class LegacyReserveFixture {
    static final String LEGACY = "/api/v1/inventory/test-fixtures/reservations";
    static final String INTERNAL = "/internal/v1/test-fixtures/reservations";
    private final InventoryService service;

    LegacyReserveFixture(InventoryService service) {
        this.service = service;
    }

    @PostMapping(LEGACY)
    Reservation reserve(@Valid @RequestBody ReserveRequest request, @RequestHeader("Idempotency-Key") String key) {
        return service.reserve(request, key);
    }

    @PostMapping(INTERNAL)
    InventoryContractResponses.ReserveResponse internal(@Valid @RequestBody ReserveRequest request,
            @RequestHeader("Idempotency-Key") String key) {
        return InventoryContractResponses.reserve(service.reserve(request, key));
    }
}
