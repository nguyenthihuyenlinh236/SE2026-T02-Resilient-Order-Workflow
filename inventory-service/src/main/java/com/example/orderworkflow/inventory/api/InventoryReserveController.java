package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.api.InventoryDtos.Reservation;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.InventoryCommitService.CommitResult;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.InventoryService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InventoryReserveController {
    private final InventoryService service;
    private final InventoryForwardService forward;

    public InventoryReserveController(InventoryService service, InventoryForwardService forward) {
        this.service = service;
        this.forward = forward;
    }

    @PostMapping("/api/v1/inventory/reservations")
    public Reservation replayLegacy(@Valid @RequestBody ReserveRequest request,
            @RequestHeader("Idempotency-Key") String key) {
        return service.replayLegacyReserve(request, key);
    }

    @PostMapping("/internal/v1/reservations")
    public JsonNode reserve(@RequestBody byte[] body, @RequestHeader("X-Command-Id") String command,
            @RequestHeader("X-Correlation-Id") String correlation, @RequestHeader("Idempotency-Key") String key) {
        var request = ForwardInventoryEnvelope.validateReserve(body, command, correlation, key);
        return forward.reserve(request);
    }

    @PostMapping("/internal/v1/reservations/{reservationId}/commit")
    public CommitResult commit(@PathVariable String reservationId, @RequestBody byte[] body,
            @RequestHeader("X-Command-Id") String command, @RequestHeader("X-Correlation-Id") String correlation,
            @RequestHeader("Idempotency-Key") String key) {
        var request = ForwardInventoryEnvelope.validateCommit(body, command, correlation, key, reservationId);
        return forward.commit(request);
    }
}
