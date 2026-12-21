package com.example.orderworkflow.payment.api;

import com.example.orderworkflow.payment.repository.PaymentClosureBindings.Binding;
import com.example.orderworkflow.payment.service.PaymentCaptureClosureService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "payment.capture-closure.enabled", havingValue = "true")
class PaymentCaptureClosureController {
    private final PaymentCaptureClosureService owner;

    PaymentCaptureClosureController(PaymentCaptureClosureService owner) {
        this.owner = owner;
    }

    @PostMapping("/internal/v1/operation-closures")
    JsonNode close(HttpServletRequest request, @RequestBody byte[] body) {
        var r = PaymentCaptureClosureRequest.parse(request, body);
        String originalKey = "payment:capture:" + r.obligationId() + ":" + r.attemptId() + ":v1";
        String closureKey = "closure:payment-service:CAPTURE:" + r.originalCommand() + ":" + r.attemptId() + ":v1";
        var binding = new Binding(r.closureId(), r.closureIntent(), r.closureCommand(), r.originalIntent(),
                r.originalCommand(), r.orderId(), r.obligationId(), r.attemptId(), r.ownerPrincipalId(),
                originalKey, closureKey, r.originalHash(), r.requestHash());
        var proof = owner.close(binding, r.claimToken(), r.generation(), r.correlationId());
        var response = new ObjectMapper().createObjectNode();
        response.put("closureId", r.closureId());
        response.set("status", proof.required("status"));
        response.set("reasonCode", proof.required("reasonCode"));
        response.set("effectId", proof.required("closure").required("effectId"));
        response.set("closedAt", proof.required("closure").required("closedAt"));
        return response;
    }
}
