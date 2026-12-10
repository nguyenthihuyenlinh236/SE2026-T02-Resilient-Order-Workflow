package com.example.orderworkflow.payment.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.orderworkflow.payment.api.PaymentDtos.CaptureRequest;
import com.example.orderworkflow.payment.api.PaymentDtos.CaptureResponse;
import com.example.orderworkflow.payment.service.PaymentCaptureService;
import com.example.orderworkflow.payment.service.PaymentException;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/internal/v1/payments")
public class PaymentController {
    private final PaymentCaptureService service;

    public PaymentController(PaymentCaptureService service) {
        this.service = service;
    }

    @PostMapping("/captures")
    public CaptureResponse capture(@Valid @RequestBody CaptureRequest request,
            @RequestHeader(PaymentOrderAuthentication.COMMAND) String command,
            @RequestHeader(PaymentOrderAuthentication.CORRELATION) String correlation,
            @RequestHeader("Idempotency-Key") String key) {
        if (!command.equals(request.commandId()) || !correlation.equals(request.correlationId())) {
            throw new PaymentException(400, "HEADER_BODY_MISMATCH", "Tracing headers do not match the body");
        }
        return service.capture(request, key);
    }

    @GetMapping("/{paymentId}")
    public CaptureResponse byPaymentId(@PathVariable String paymentId) {
        return service.getByPaymentId(paymentId);
    }

    @GetMapping("/by-idempotency-key/{key}")
    public CaptureResponse byIdempotencyKey(@PathVariable String key) {
        return service.getByIdempotencyKey(key);
    }
}
