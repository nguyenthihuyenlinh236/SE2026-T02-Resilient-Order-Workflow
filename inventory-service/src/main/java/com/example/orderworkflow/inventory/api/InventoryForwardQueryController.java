package com.example.orderworkflow.inventory.api;

import com.example.orderworkflow.inventory.api.InventoryDtos.ForwardOperationResult;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.service.Identifiers;
import com.example.orderworkflow.inventory.service.InventoryException;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/inventory/operations")
public class InventoryForwardQueryController {
    private final InventoryOperations operations;

    public InventoryForwardQueryController(InventoryOperations operations) {
        this.operations = operations;
    }

    @GetMapping("/{operationId}")
    public ForwardOperationResult byId(@PathVariable String operationId) {
        Identifiers.require(operationId, "operationId");
        UUID id;
        try {
            id = UUID.fromString(operationId);
        } catch (IllegalArgumentException e) {
            throw notFound();
        }
        if (!id.toString().equals(operationId)) throw notFound();
        return operations.findForwardById(id).orElseThrow(InventoryForwardQueryController::notFound);
    }

    @GetMapping("/by-idempotency-key/{key}")
    public ForwardOperationResult byKey(@PathVariable String key) {
        // Spring MVC supplies the decoded path variable. A second decode would change the key.
        if (!key.matches("[!-~]{1,512}")) {
            throw new InventoryException(400, "VALIDATION_ERROR", "Invalid idempotency key");
        }
        return operations.findForwardByKey(key).orElseThrow(InventoryForwardQueryController::notFound);
    }

    private static InventoryException notFound() {
        return new InventoryException(404, "OPERATION_NOT_FOUND", "No completed Forward operation found");
    }
}
