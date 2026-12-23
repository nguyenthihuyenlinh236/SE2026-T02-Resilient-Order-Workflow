package com.example.orderworkflow.payment.api;

import com.example.orderworkflow.payment.repository.RefundQueryRepository;
import com.example.orderworkflow.payment.service.CanonicalRefundCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundHttpFacade;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/payments")
public class RefundController {
    private final CanonicalRefundHttpFacade facade;
    private final RefundQueryRepository queries;

    public RefundController(CanonicalRefundHttpFacade facade, RefundQueryRepository queries) {
        this.facade = facade;
        this.queries = queries;
    }

    @PostMapping("/{paymentId}/refunds")
    public JsonNode refund(@PathVariable String paymentId, @RequestBody byte[] body,
            @RequestHeader(PaymentOrderAuthentication.COMMAND) String command,
            @RequestHeader(PaymentOrderAuthentication.CORRELATION) String correlation,
            @RequestHeader("Idempotency-Key") String key) {
        return facade.refund(CanonicalRefundCommand.parse(paymentId, body, command, correlation, key));
    }

    @GetMapping("/refunds/{refundId}")
    public RefundQueryRepository.Snapshot byId(@PathVariable String refundId) {
        return queries.findByRefundId(refundId);
    }

    @GetMapping("/refunds/by-idempotency-key/{key}")
    public RefundQueryRepository.Snapshot byKey(@PathVariable String key) {
        return queries.findByKey(key);
    }
}
