package com.example.orderworkflow.order.repository;

import java.math.BigDecimal;

public final class OrderRecords {
    private OrderRecords() { }

    public record CatalogProduct(String sku, String name, BigDecimal unitPrice, String currency, boolean active) { }
    public record IdempotencyRecord(String payloadHash, String hashVersion, Integer responseCode,
            String responsePayload) { }
}
