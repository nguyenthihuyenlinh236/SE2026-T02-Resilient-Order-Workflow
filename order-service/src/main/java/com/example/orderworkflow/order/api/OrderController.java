package com.example.orderworkflow.order.api;

import java.io.IOException;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindException;
import org.springframework.validation.Validator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

import com.example.orderworkflow.order.api.OrderDtos.CatalogResponse;
import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.GetOrderResponse;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletRequest;

@RestController
public class OrderController {
    private final OrderService service;
    private final ObjectMapper json;
    private final Validator validator;

    public OrderController(OrderService service, ObjectMapper json, Validator validator) {
        this.service = service;
        this.json = json;
        this.validator = validator;
    }

    @PostMapping(path = "/api/v1/orders", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> create(
            @AuthenticationPrincipal OrderPrincipal principal,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Correlation-Id", required = false) String correlationId,
            @RequestBody byte[] body, HttpServletRequest httpRequest) throws BindException {
        CreateOrderRequest request;
        try {
            request = json.treeToValue(CanonicalJson.object(json, body), CreateOrderRequest.class);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new HttpMessageNotReadableException("Invalid Create Order JSON", invalid,
                    new ServletServerHttpRequest(httpRequest));
        }

        var errors = new BeanPropertyBindingResult(request, "createOrderRequest");
        validator.validate(request, errors);
        if (errors.hasErrors()) {
            throw new BindException(errors);
        }

        var result = service.create(request, principal, idempotencyKey, correlationId);
        return ResponseEntity.status(result.status()).header("X-Correlation-Id", result.correlationId())
                .body(result.body());
    }

    @GetMapping("/api/v1/orders/{orderId}")
    public ResponseEntity<GetOrderResponse> get(@PathVariable String orderId,
            @AuthenticationPrincipal OrderPrincipal principal) {
        var result = service.get(orderId, principal);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Correlation-Id", result.correlationId()).body(result);
    }

    @GetMapping("/api/v1/catalog/items")
    public ResponseEntity<CatalogResponse> catalog(@RequestParam(required = false) String storeId,
            WebRequest request) {
        var catalog = service.catalog(storeId);
        String etag = "\"" + catalog.priceVersion() + "\"";
        if (request.checkNotModified(etag)) {
            return ResponseEntity.status(304).cacheControl(CacheControl.noCache().cachePrivate()).eTag(etag).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noCache().cachePrivate()).eTag(etag).body(catalog);
    }
}
