package com.example.orderworkflow.order.repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.example.orderworkflow.order.api.OrderDtos.AttemptView;
import com.example.orderworkflow.order.api.OrderDtos.OrderView;
import com.example.orderworkflow.order.api.OrderDtos.PricedItem;
import com.example.orderworkflow.order.repository.OrderRecords.CatalogProduct;
import com.example.orderworkflow.order.repository.OrderRecords.IdempotencyRecord;
import com.example.orderworkflow.order.service.OrderException;

@Repository
public class OrderRepository {
    private final JdbcTemplate jdbc;

    public OrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean claimIdempotencyKey(String owner, String key, String payloadHash, String hashVersion) {
        return jdbc.update("""
                INSERT INTO order_idempotency(owner_principal_id, idempotency_key, payload_hash, hash_schema_version)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, owner, key, payloadHash, hashVersion) == 1;
    }

    public Optional<IdempotencyRecord> findIdempotency(String owner, String key) {
        return jdbc.query("""
                SELECT payload_hash, hash_schema_version, response_code, response_payload::text
                FROM order_idempotency WHERE owner_principal_id=? AND idempotency_key=?
                """, (rs, row) -> new IdempotencyRecord(rs.getString(1), rs.getString(2),
                        rs.getObject(3, Integer.class), rs.getString(4)), owner, key).stream().findFirst();
    }

    public List<CatalogProduct> lockCatalog(String storeId, List<String> skus) {
        String placeholders = String.join(",", Collections.nCopies(skus.size(), "?"));
        List<Object> parameters = new ArrayList<>();
        parameters.add(storeId);
        parameters.addAll(skus);
        return jdbc.query("SELECT sku, product_name, unit_price, currency, active FROM product_catalog "
                        + "WHERE store_id = ? AND sku IN (" + placeholders + ") ORDER BY sku FOR SHARE",
                (rs, row) -> catalogProduct(rs), parameters.toArray());
    }

    public List<CatalogProduct> findCatalog(String storeId) {
        return jdbc.query("""
                SELECT sku, product_name, unit_price, currency, active FROM product_catalog WHERE store_id=?
                """, (rs, row) -> catalogProduct(rs), storeId);
    }

    private static CatalogProduct catalogProduct(ResultSet rs) throws SQLException {
        return new CatalogProduct(rs.getString("sku"), rs.getString("product_name"), rs.getBigDecimal("unit_price"),
                rs.getString("currency"), rs.getBoolean("active"));
    }

    public Instant databaseTime() {
        return jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    public void insertOrder(String orderId, String owner, String storeId, BigDecimal total,
            String currency, String reservationId, String correlationId, Instant createdAt, Instant expireAt,
            String paymentMethod, String consentReference) {
        var now = Timestamp.from(createdAt);
        jdbc.update("""
                INSERT INTO orders(order_id, customer_id, client_id, owner_principal_id, store_id, status,
                    total_amount, currency, reservation_id, correlation_id, created_at, updated_at, expire_at,
                    payment_method, payment_consent_at, payment_consent_reference, consent_status)
                VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'VERIFIED')
                """, orderId, owner, owner, owner, storeId, total, currency, reservationId, correlationId,
                now, now, Timestamp.from(expireAt), paymentMethod, now, consentReference);
    }

    public void insertItems(String orderId, Map<String, Integer> quantities, Map<String, CatalogProduct> products) {
        for (var entry : quantities.entrySet()) {
            var product = products.get(entry.getKey());
            jdbc.update("""
                    INSERT INTO order_items(order_id, sku, quantity, unit_price, currency) VALUES (?, ?, ?, ?, ?)
                    """, orderId, entry.getKey(), entry.getValue(), product.unitPrice(), product.currency());
        }
    }

    public void completeIdempotency(String owner, String key, String orderId, int status, String responsePayload) {
        int changed = jdbc.update("""
                UPDATE order_idempotency SET response_code=?, response_payload=CAST(? AS jsonb),
                    order_id=?, completed_at=clock_timestamp()
                WHERE owner_principal_id=? AND idempotency_key=? AND completed_at IS NULL
                """, status, responsePayload, orderId, owner, key);
        if (changed != 1) {
            throw new IllegalStateException("Idempotency result could not be completed");
        }
    }

    // The caller holds a repeatable-read snapshot across the aggregate and its collections.
    public Optional<OrderView> findReadableOrder(String orderId, String principalId) {
        var order = jdbc.query("""
                SELECT o.status, o.created_at, o.expire_at,
                    o.store_id, o.total_amount, o.currency, o.payment_consent_reference, o.reservation_status,
                    o.correlation_id, p.obligation_id, p.current_attempt_id
                FROM orders o LEFT JOIN payment_obligations p USING(order_id)
                JOIN users reader ON reader.principal_id=? AND reader.status='ACTIVE'
                WHERE o.order_id=? AND o.consent_status='VERIFIED' AND o.owner_principal_id IS NOT NULL
                  AND (('CUSTOMER'=ANY(reader.roles) AND o.owner_principal_id=reader.principal_id)
                    OR ('OPERATOR'=ANY(reader.roles) AND ('ORDER_READ:' || o.order_id)=ANY(reader.roles)))
                """, (rs, row) -> new OrderView(orderId, rs.getString("status"), rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("expire_at").toInstant(), rs.getString("store_id"), List.of(),
                    rs.getBigDecimal("total_amount").toPlainString(), rs.getString("currency"),
                    rs.getString("payment_consent_reference"), rs.getString("reservation_status"),
                    rs.getObject("obligation_id", UUID.class), rs.getObject("current_attempt_id", UUID.class),
                    List.of(), rs.getString("correlation_id")), principalId, orderId).stream().findFirst();
        if (order.isEmpty() && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM orders WHERE order_id=?)", Boolean.class, orderId))) {
            throw new OrderException(403, "ORDER_ACCESS_DENIED", "Access denied");
        }

        return order.map(summary -> {
            var items = jdbc.query("""
                    SELECT sku, quantity, unit_price, quantity*unit_price AS line_total
                    FROM order_items WHERE order_id=? ORDER BY sku COLLATE "C"
                    """, (rs, row) -> new PricedItem(rs.getString(1), rs.getInt(2),
                            rs.getBigDecimal(3).toPlainString(), rs.getBigDecimal(4).toPlainString()), orderId);
            var attempts = jdbc.query("""
                    SELECT attempt_id, payment_id, status,
                        CASE WHEN reason_code = 'PROVIDER_DECLINED' THEN reason_code END AS public_reason,
                        retryable
                    FROM payment_attempts WHERE obligation_id=? ORDER BY ordinal
                    """, (rs, row) -> new AttemptView(rs.getObject(1, UUID.class), rs.getString(2),
                            rs.getString(3), rs.getString(4), rs.getBoolean(5)), summary.obligationId());
            return new OrderView(summary.orderId(), summary.status(), summary.createdAt(), summary.expireAt(),
                    summary.storeId(), items, summary.totalAmount(), summary.currency(), summary.consentReference(),
                    summary.reservationStatus(), summary.obligationId(), summary.currentAttemptId(), attempts,
                    summary.correlationId());
        });
    }
}
