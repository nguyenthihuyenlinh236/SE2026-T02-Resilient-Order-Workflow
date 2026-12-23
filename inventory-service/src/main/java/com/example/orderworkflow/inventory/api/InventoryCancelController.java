package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.api.InventoryDtos.CancelRequest;
import com.example.orderworkflow.inventory.api.InventoryDtos.CancelResult;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryLifecycleService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
public class InventoryCancelController {
    private final InventoryLifecycleService lifecycle;
    private final InventoryJournalProofs proofs;

    public InventoryCancelController(InventoryLifecycleService lifecycle, InventoryJournalProofs proofs) {
        this.lifecycle = lifecycle;
        this.proofs = proofs;
    }

    @PostMapping("/api/v1/inventory/orders/{orderId}/cancel")
    public CancelResult legacy(@PathVariable String orderId, @RequestBody byte[] body, HttpServletRequest http) {
        var request = ForwardInventoryEnvelope.cancelBody(body);
        if (!legacyShape(request)) throw new InventoryException(400, "INVALID_REQUEST", "Expected legacy Cancel");
        return legacyReplay(orderId, request, single(http, "Idempotency-Key"));
    }

    private static boolean legacyShape(JsonNode request) {
        return request.size() == 2 && request.path("orderId").isTextual() && request.path("reason").isTextual();
    }

    private CancelResult legacyReplay(String orderId, JsonNode request, String key) {
        return lifecycle.replayCancel(orderId, new CancelRequest(request.get("orderId").textValue(),
                request.get("reason").textValue()), key);
    }

    @PostMapping("/internal/v1/orders/{orderId}/cancel")
    public Object cancel(@PathVariable String orderId, @RequestBody byte[] body, HttpServletRequest http) {
        var request = ForwardInventoryEnvelope.cancelBody(body);
        String key = single(http, "Idempotency-Key");
        if (legacyShape(request)) return legacyReplay(orderId, request, key);
        var cancel = ForwardInventoryEnvelope.validateCancel(request, single(http, "X-Command-Id"),
                single(http, "X-Correlation-Id"), key, orderId);
        // Replay only. No activation path until the owner transaction is available.
        return proofs.replayCancel(cancel.identity()).orElseThrow(() ->
                new InventoryException(409, "GATE_DENIED", "Canonical Cancel is disabled"));
    }

    private static String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        String value = values.hasMoreElements() ? values.nextElement() : null;
        if (value == null || values.hasMoreElements()) {
            throw new InventoryException(400, "VALIDATION_ERROR", "Expected one " + name);
        }
        return value;
    }
}
