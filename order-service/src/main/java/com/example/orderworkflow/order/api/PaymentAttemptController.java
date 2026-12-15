package com.example.orderworkflow.order.api;

import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.PaymentAttemptAuthorization;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "order.payment-attempt.http-enabled", havingValue = "true")
public class PaymentAttemptController {
    private static final Logger log = LoggerFactory.getLogger(PaymentAttemptController.class);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");

    private final PaymentAttemptAuthorization authorization;
    private final ObjectMapper json;

    public PaymentAttemptController(PaymentAttemptAuthorization authorization, ObjectMapper json) {
        this.authorization = authorization;
        this.json = json;
    }

    @PostMapping(path = "/api/v1/orders/{orderId}/payment-attempts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> authorize(@PathVariable String orderId,
            @AuthenticationPrincipal OrderPrincipal principal, @RequestBody byte[] body, HttpServletRequest request) {
        var keys = request.getHeaders("Idempotency-Key");
        var correlations = request.getHeaders("X-Correlation-Id");
        if (!IDENTIFIER.matcher(orderId).matches() || !keys.hasMoreElements() || request.getQueryString() != null) {
            throw invalid();
        }
        String key = keys.nextElement();
        String correlation = correlations.hasMoreElements() ? correlations.nextElement() : UUID.randomUUID().toString();
        if (keys.hasMoreElements() || correlations.hasMoreElements() || !IDENTIFIER.matcher(correlation).matches()) {
            throw invalid();
        }

        JsonNode payload;
        try {
            payload = CanonicalJson.object(json, body);
            CanonicalJson.encode(payload); // Reject escaped unpaired surrogates before authorization.
        } catch (IOException | IllegalArgumentException malformed) {
            throw invalid();
        }
        if (payload.size() != 2 || !payload.path("paymentMethod").isTextual()
                || !payload.path("consentReference").isTextual()) {
            throw invalid();
        }

        try {
            var snapshot = authorization.authorize(principal, orderId, key, payload.path("paymentMethod").textValue(),
                    payload.path("consentReference").textValue());
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                    .header("X-Correlation-Id", correlation).body(snapshot);
        } catch (DataAccessException | TransactionException | IllegalStateException unavailable) {
            log.warn("Payment attempt authorization unavailable orderId={} correlationId={} failureType={}",
                    orderId, correlation, unavailable.getClass().getSimpleName());
            throw new OrderException(503, "SERVICE_UNAVAILABLE", "Payment attempt authorization unavailable");
        }
    }

    private static OrderException invalid() {
        return new OrderException(400, "VALIDATION_ERROR", "Invalid payment attempt request");
    }
}
