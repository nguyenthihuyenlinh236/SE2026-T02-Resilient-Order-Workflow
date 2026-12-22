package com.example.orderworkflow.inventory.api;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import com.example.orderworkflow.inventory.api.InventoryDtos.*;
import com.example.orderworkflow.inventory.api.InventoryContractResponses.ReleaseResponse;
import com.example.orderworkflow.inventory.service.InventoryLifecycleService;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.io.IOException;
import java.util.Set;

@RestController
public class InventoryReleaseController {
    private static final ObjectMapper WIRE = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final Set<String> LEGACY_FIELDS =
            Set.of("orderId", "commandId", "correlationId");

    private final InventoryLifecycleService lifecycle;
    private final InventoryForwardService forward;
    private final boolean releaseEnabled;

    public InventoryReleaseController(
            InventoryLifecycleService lifecycle,
            InventoryForwardService forward,
            @Value("${INVENTORY_CANONICAL_RELEASE_ENABLED:false}") boolean releaseEnabled) {
        this.lifecycle = lifecycle;
        this.forward = forward;
        this.releaseEnabled = releaseEnabled;
    }

    @PostMapping("/internal/v1/reservations/{reservationId}/release")
    public Object release(@PathVariable String reservationId,
            @RequestBody byte[] body,
            @RequestHeader(value = "X-Command-Id", required = false) String command,
            @RequestHeader("X-Correlation-Id") String correlation,
            @RequestHeader("Idempotency-Key") String key) {

        JsonNode request;
        try {
            request = WIRE.readTree(
                    java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                            .decode(java.nio.ByteBuffer.wrap(body)).toString());
        } catch (IOException e) {
            throw invalid();
        }

        if (request == null || !request.isObject()) {
            throw invalid();
        }

        if (request.size() == LEGACY_FIELDS.size()
                && LEGACY_FIELDS.stream().allMatch(
                    field -> request.path(field).isTextual())) {

            InternalReleaseRequest legacy;
            try {
                legacy = WIRE.treeToValue(request, InternalReleaseRequest.class);
            } catch (IOException e) {
                throw invalid();
            }

            if ((command != null && !command.equals(legacy.commandId()))
                    || !legacy.correlationId().equals(correlation)) {
                throw new InventoryException(400, "HEADER_BODY_MISMATCH",
                        "Command and correlation headers must match the body");
            }

            var result = lifecycle.replayInternalRelease(reservationId, legacy, key);
            return new ReleaseResponse(result.reservationId(), result.orderId(),
                    result.status(), result.releasedAt());
        }

        var canonical = ForwardInventoryEnvelope.validateRelease(
                body, command, correlation, key, reservationId);

        return forward.release(canonical, releaseEnabled);
    }

    @PostMapping("/api/v1/inventory/reservations/{reservationId}/release")
    public ReleaseResult legacyRelease(@PathVariable String reservationId,
            @Valid @RequestBody ReleaseRequest request,
            @RequestHeader("Idempotency-Key") String key) {
        return lifecycle.replayRelease(reservationId, request, key);
    }

    private static InventoryException invalid() {
        return new InventoryException(400, "VALIDATION_ERROR",
                "Invalid Release request");
    }
}
