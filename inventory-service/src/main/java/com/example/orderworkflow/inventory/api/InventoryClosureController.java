package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.service.InventoryClosureService;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "inventory.closure.owner-enabled", havingValue = "true")
public class InventoryClosureController {

    static final String PATH = "/internal/v1/operation-closures";

    private final InventoryClosureService service;

    public InventoryClosureController(InventoryClosureService service) {
        this.service = service;
    }

    @PostMapping(PATH)
    public JsonNode close(HttpServletRequest request, @RequestBody byte[] wire) {
        var parsed = InventoryClosureRequest.parse(request, wire);
        try {
            return response(service.close(
                    parsed.binding(),
                    parsed.claimToken(),
                    parsed.generation(),
                    parsed.correlationId()));
        } catch (DataAccessException | TransactionException e) {
            throw unavailable();
        }
    }

    @org.springframework.web.bind.annotation.GetMapping(PATH + "/{closureId}")
    public JsonNode read(
            @org.springframework.web.bind.annotation.PathVariable String closureId,
            HttpServletRequest request,
            @RequestBody(required = false) byte[] body) {

        var correlation = request.getHeaders("X-Correlation-Id");

        if (!closureId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                || !correlation.hasMoreElements()
                || !InventoryTracing.validHeader(correlation.nextElement())
                || correlation.hasMoreElements()
                || !request.getParameterMap().isEmpty()
                || (body != null && body.length != 0)
                || request.getHeader("Idempotency-Key") != null
                || request.getHeader("X-Command-Id") != null
                || request.getHeader("X-Closure-Intent-Id") != null
                || request.getHeader("X-Closure-Command-Id") != null
                || request.getHeader("X-Closure-Request-Hash") != null) {
            throw new InventoryException(400, "VALIDATION_ERROR",
                    "Invalid Closure lookup");
        }

        try {
            return response(service.read(closureId));
        } catch (DataAccessException | TransactionException e) {
            throw unavailable();
        }
    }

    static JsonNode response(JsonNode proof) {
        if (proof == null || !proof.isObject()
                || !proof.path("closure").isObject()
                || !proof.has("status") || !proof.has("reasonCode")) {
            throw unavailable();
        }

        var closure = proof.get("closure");
        if (!closure.has("closureId") || !closure.has("effectId")
                || !closure.has("closedAt")) {
            throw unavailable();
        }

        var result = JsonNodeFactory.instance.objectNode();
        result.set("closureId", closure.get("closureId"));
        result.set("status", proof.get("status"));
        result.set("effectId", closure.get("effectId"));
        result.set("reasonCode", proof.get("reasonCode"));
        result.set("closedAt", closure.get("closedAt"));
        return result;
    }

    private static InventoryException unavailable() {
        return new InventoryException(503, "SERVICE_UNAVAILABLE",
                "Inventory Closure is unavailable");
    }
}
