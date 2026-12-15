package com.example.orderworkflow.order.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.example.orderworkflow.order.api.OrderDtos.CatalogItem;
import com.example.orderworkflow.order.api.OrderDtos.CatalogResponse;
import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ErrorBody;
import com.example.orderworkflow.order.api.OrderDtos.ErrorResponse;
import com.example.orderworkflow.order.api.OrderDtos.GetOrderResponse;
import com.example.orderworkflow.order.api.OrderDtos.OrderResponse;
import com.example.orderworkflow.order.repository.OrderRecords.CatalogProduct;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.OrderRepository;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.security.PublicAccounts;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class OrderService {
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$");
    private static final Pattern KEY = Pattern.compile("^[!-~]{1,512}$");
    private static final String CREATE_HASH_VERSION = "create-order-v1";
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");

    private final OrderRepository repository;
    private final Duration ttl;
    private final ObjectMapper objectMapper;
    private final SagaRepository sagaRepository;
    private final SagaPersistenceRepository persistence;
    private final PublicAccounts accounts;

    public OrderService(OrderRepository repository, SagaRepository sagaRepository,
            SagaPersistenceRepository persistence, PublicAccounts accounts, ObjectMapper objectMapper,
            @org.springframework.beans.factory.annotation.Value("${order.ttl:15m}") Duration ttl) {
        this.repository = repository;
        this.sagaRepository = sagaRepository;
        this.persistence = persistence;
        this.accounts = accounts;
        this.objectMapper = objectMapper;
        this.ttl = ttl;
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("order.ttl must be positive");
        }
    }

    public record CreateResult(int status, String correlationId, JsonNode body) { }

    @Transactional
    public CreateResult create(CreateOrderRequest request, OrderPrincipal principal, String key,
            String requestedCorrelationId) {
        String owner = requireCustomer(principal);
        validateKey(key);
        if (!"MOCK_BALANCE".equals(request.paymentMethod()) || !Boolean.TRUE.equals(request.paymentConsent())) {
            throw validation("paymentMethod must be MOCK_BALANCE and paymentConsent must be true");
        }
        if (!validText(request.storeId(), 100)) {
            throw new OrderException(400, "INVALID_STORE", "storeId is invalid");
        }
        var quantities = normalize(request);
        var items = quantities.entrySet().stream()
                .map(entry -> Map.<String, Object>of("sku", entry.getKey(), "quantity", entry.getValue())).toList();
        String correlation = correlationId(requestedCorrelationId);
        String payloadHash = CanonicalJson.sha256(objectMapper.valueToTree(Map.of("storeId", request.storeId(),
                "items", items, "paymentMethod", request.paymentMethod(), "paymentConsent", request.paymentConsent())));

        if (!repository.claimIdempotencyKey(owner, key, payloadHash, CREATE_HASH_VERSION)) {
            var existing = repository.findIdempotency(owner, key)
                    .orElseThrow(() -> new IllegalStateException("Conflicting idempotency record is unavailable"));
            if (!CREATE_HASH_VERSION.equals(existing.hashVersion())) {
                throw new IllegalStateException("Stored idempotency hash version is unsupported");
            }
            if (!existing.payloadHash().equals(payloadHash)) {
                throw new OrderException(409, "IDEMPOTENCY_KEY_CONFLICT",
                        "Idempotency-Key was already used with a different payload");
            }
            if (existing.responseCode() == null || existing.responsePayload() == null) {
                throw new IllegalStateException("Idempotency result is incomplete");
            }
            return readResponse(existing.responseCode(), existing.responsePayload());
        }

        List<String> skus = List.copyOf(quantities.keySet());
        Map<String, CatalogProduct> products = new LinkedHashMap<>();
        for (var product : repository.lockCatalog(request.storeId(), skus)) {
            products.put(product.sku(), product);
        }

        BigDecimal total;
        try {
            validateCatalog(skus, products);
            total = calculateTotal(quantities, products);
        } catch (OrderException rejection) {
            // Pricing validation is the only authoritative rejection boundary after arbitration.
            // The Order aggregate has not been written at this point.
            var error = new ErrorResponse(new ErrorBody(rejection.code(), rejection.getMessage(),
                    List.of(), correlation, false));
            return complete(owner, key, null, rejection.status(), correlation, error);
        }

        var createdAt = repository.databaseTime();
        var expireAt = createdAt.plus(ttl);
        String orderId = "ORD-" + UUID.randomUUID();
        String reservationId = "RES-" + UUID.randomUUID();
        String currency = products.values().iterator().next().currency();
        repository.insertOrder(orderId, owner, request.storeId(), total, currency, reservationId,
                correlation, createdAt, expireAt, "MOCK_ACCOUNT", "CONSENT-" + UUID.randomUUID());
        repository.insertItems(orderId, quantities, products);
        sagaRepository.insertSaga(orderId);
        sagaRepository.bootstrapReserve(orderId, owner, reservationId, request.storeId(), items);
        var response = new OrderResponse(orderId, "PENDING", createdAt, expireAt, correlation);
        return complete(owner, key, orderId, 202, correlation, response);
    }

    private CreateResult complete(String owner, String key, String orderId, int status, String correlation,
            Object response) {
        JsonNode body = objectMapper.valueToTree(response);
        repository.completeIdempotency(owner, key, orderId, status, body.toString());
        return new CreateResult(status, correlation, body);
    }

    @Transactional(readOnly = true)
    public CatalogResponse catalog(String storeId) {
        if (!validText(storeId, 100)) {
            throw new OrderException(400, "INVALID_STORE", "storeId is invalid");
        }
        var products = repository.findCatalog(storeId);
        if (products.isEmpty()) {
            throw new OrderException(404, "CATALOG_NOT_FOUND", "Catalog was not found");
        }
        String currency = products.get(0).currency();
        if (!"VND".equals(currency) || products.stream().anyMatch(product -> !currency.equals(product.currency()))) {
            throw new IllegalStateException("Catalog cannot be represented with one supported currency");
        }
        var items = products.stream().sorted(Comparator.comparing(CatalogProduct::sku))
                .map(product -> new CatalogItem(product.sku(), product.name(), product.unitPrice().toPlainString(),
                        product.active())).toList();
        String version = CanonicalJson.sha256(objectMapper.valueToTree(
                Map.of("storeId", storeId, "currency", currency, "items", items)));
        return new CatalogResponse(storeId, currency, version, items);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public GetOrderResponse get(String orderId, OrderPrincipal principal) {
        validateIdentifier(orderId, "orderId");
        if (principal == null || !accounts.current(principal)) {
            throw new OrderException(401, "UNAUTHENTICATED", "Authentication required");
        }
        var order = repository.findReadableOrder(orderId, principal.principalId())
                .orElseThrow(() -> new OrderException(404, "ORDER_NOT_FOUND", "Order was not found"));
        if (!principal.roles().contains("CUSTOMER")) {
            return GetOrderResponse.from(order, false, null);
        }
        // Advisory only. A later request must recheck under the canonical mutation locks.
        var eligibility = persistence.retryEligibility(orderId, principal.principalId());
        return GetOrderResponse.from(order, eligibility.canRetryPayment(), eligibility.retryReason());
    }

    private static String requireCustomer(OrderPrincipal principal) {
        if (principal == null) {
            throw new OrderException(401, "UNAUTHENTICATED", "Authentication required");
        }
        if (!principal.roles().contains("CUSTOMER")) {
            throw new OrderException(403, "FORBIDDEN", "Access denied");
        }
        return principal.principalId();
    }

    private static boolean validText(String text, int maxLength) {
        return text != null && !text.isBlank() && text.length() <= maxLength && text.indexOf(0) < 0
                && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }

    private static BigDecimal calculateTotal(Map<String, Integer> quantities, Map<String, CatalogProduct> products) {
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        for (var item : quantities.entrySet()) {
            BigDecimal line = products.get(item.getKey()).unitPrice()
                    .multiply(BigDecimal.valueOf(item.getValue()));
            total = total.add(line);
            if (line.scale() > 2 || total.compareTo(MAX_AMOUNT) > 0) {
                throw validation("Order amount exceeds the supported decimal range");
            }
        }
        return total;
    }

    private static TreeMap<String, Integer> normalize(CreateOrderRequest request) {
        var quantities = new TreeMap<String, Integer>();
        for (var item : request.items()) {
            if (!validText(item.sku(), 128)) {
                throw validation("sku is invalid");
            }
            try {
                quantities.merge(item.sku(), item.quantity(), Math::addExact);
            } catch (ArithmeticException exception) {
                throw validation("Combined quantity exceeds the supported integer range");
            }
        }
        return quantities;
    }

    private static void validateCatalog(List<String> skus, Map<String, CatalogProduct> products) {
        if (products.size() != skus.size()) {
            throw validation("One or more products do not exist in the requested store");
        }
        String currency = null;
        for (String sku : skus) {
            var product = products.get(sku);
            if (product == null || !product.active()) {
                throw validation("One or more products are not available for ordering");
            }
            if (product.unitPrice().signum() <= 0 || product.unitPrice().scale() > 2) {
                throw validation("Product price is invalid");
            }
            if (currency == null) {
                currency = product.currency();
            } else if (!currency.equals(product.currency())) {
                throw validation("All Order items must use the same currency");
            }
        }
        if (!"VND".equals(currency)) {
            throw validation("Only VND products are supported");
        }
    }

    private CreateResult readResponse(int status, String value) {
        try {
            var body = objectMapper.readTree(value);
            String correlation = (status == 202 ? body : body.path("error")).path("correlationId").asText();
            if (correlation.isEmpty()) {
                throw new IllegalStateException("Stored idempotency response is missing its correlation ID");
            }
            return new CreateResult(status, correlation, body);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored idempotency response is invalid", exception);
        }
    }

    private static String correlationId(String value) {
        if (value == null || value.isBlank()) {
            return UUID.randomUUID().toString();
        }
        validateIdentifier(value, "X-Correlation-Id");
        return value;
    }

    private static void validateKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new OrderException(400, "VALIDATION_ERROR",
                    "Idempotency-Key must contain 1 to 512 printable ASCII characters without whitespace");
        }
    }

    private static void validateIdentifier(String value, String field) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new OrderException(400, "INVALID_IDENTIFIER", field + " is invalid");
        }
    }

    private static OrderException validation(String message) {
        return new OrderException(400, "VALIDATION_ERROR", message);
    }

}
