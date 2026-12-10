package com.example.orderworkflow.order.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public final class OrderDtos {
    private OrderDtos() { }

    public record ItemRequest(
            @NotBlank @Size(max = 128) @JsonDeserialize(using = StrictStringDeserializer.class) String sku,
            @NotNull @Positive @JsonDeserialize(using = StrictQuantityDeserializer.class) Integer quantity) { }

    public record CreateOrderRequest(
            @NotBlank @Size(max = 100) @JsonDeserialize(using = StrictStringDeserializer.class) String storeId,
            @NotEmpty @Size(max = 100) List<@NotNull @Valid ItemRequest> items,
            @NotBlank @JsonDeserialize(using = StrictStringDeserializer.class) String paymentMethod,
            @NotNull @JsonDeserialize(using = StrictBooleanDeserializer.class) Boolean paymentConsent) { }

    public record CatalogItem(String sku, String name, String unitPrice, boolean availableForOrder) { }
    public record CatalogResponse(String storeId, String currency, String priceVersion, List<CatalogItem> items) { }

    public record PricedItem(String sku, int quantity, String unitPrice, String lineTotal) { }
    public record AttemptView(UUID attemptId, String paymentId, String status, String reasonCode,
            boolean retryable) { }

    // Internal projection until the authoritative retry read model is available.
    public record OrderView(String orderId, String status, Instant createdAt, Instant expireAt, String storeId,
            List<PricedItem> items, String totalAmount, String currency, String consentReference,
            String reservationStatus, UUID obligationId, UUID currentAttemptId,
            List<AttemptView> attempts, String correlationId) { }

    public record OrderResponse(String orderId, String status, Instant createdAt,
            Instant expireAt, String correlationId) { }

    public record ErrorDetail(String field, String reason) { }
    public record ErrorBody(String code, String message, List<ErrorDetail> details,
            String correlationId, boolean retryable) { }
    public record ErrorResponse(ErrorBody error) { }
}
