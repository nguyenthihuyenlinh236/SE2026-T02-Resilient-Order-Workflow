package com.example.orderworkflow.inventory;

import com.example.orderworkflow.inventory.api.InventoryContractResponses;
import com.example.orderworkflow.inventory.api.InventoryDtos.Reservation;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.api.InventoryDtos.CancelRequest;
import com.example.orderworkflow.inventory.api.InventoryDtos.CancelResult;
import com.example.orderworkflow.inventory.api.InventoryDtos.InternalReleaseRequest;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReleaseRequest;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReleaseResult;
import com.example.orderworkflow.inventory.service.InventoryLifecycleService;
import com.example.orderworkflow.inventory.service.InventoryService;
import jakarta.validation.Valid;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Exercises pre-Gate Reserve, Release and Cancel behavior in historical regression tests. */
@TestComponent
@RestController
class LegacyReserveFixture {
    static final String LEGACY = "/api/v1/inventory/test-fixtures/reservations";
    static final String INTERNAL = "/internal/v1/test-fixtures/reservations";
    private final InventoryService service;
    private final InventoryLifecycleService lifecycle;

    LegacyReserveFixture(InventoryService service, InventoryLifecycleService lifecycle) {
        this.service = service;
        this.lifecycle = lifecycle;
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

    @PostMapping(LEGACY + "/{reservationId}/release")
    ReleaseResult release(@PathVariable String reservationId, @Valid @RequestBody ReleaseRequest request,
            @RequestHeader("Idempotency-Key") String key) {
        return lifecycle.release(reservationId, request, key);
    }

    @PostMapping(INTERNAL + "/{reservationId}/release")
    InventoryContractResponses.ReleaseResponse internalRelease(@PathVariable String reservationId,
            @Valid @RequestBody InternalReleaseRequest request, @RequestHeader("Idempotency-Key") String key) {
        var result = lifecycle.releaseInternal(reservationId, request, key);
        return new InventoryContractResponses.ReleaseResponse(result.reservationId(), result.orderId(),
                result.status(), result.releasedAt());
    }

    @PostMapping({"/api/v1/inventory/test-fixtures/orders/{orderId}/cancel",
            "/internal/v1/test-fixtures/orders/{orderId}/cancel"})
    CancelResult cancel(@PathVariable String orderId, @Valid @RequestBody CancelRequest request,
            @RequestHeader("Idempotency-Key") String key) {
        return lifecycle.cancel(orderId, request, key);
    }
}
