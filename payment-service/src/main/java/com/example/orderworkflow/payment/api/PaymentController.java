package com.example.orderworkflow.payment.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.orderworkflow.payment.api.PaymentDtos.CaptureRequest;
import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalCaptureHttpFacade;
import com.example.orderworkflow.payment.service.PaymentCaptureService;
import com.example.orderworkflow.payment.service.PaymentException;

@RestController
@RequestMapping("/internal/v1/payments")
public class PaymentController {
    private static final Set<String> LEGACY_CAPTURE_FIELDS =
            Set.of("commandId", "orderId", "amount", "currency", "correlationId");

    private final PaymentCaptureService service;
    private final CanonicalCaptureReplayRepository replay;
    private final ObjectMapper json;
    private final Validator validator;
    private final CanonicalCaptureHttpFacade canonicalHttp;

    @Autowired
    public PaymentController(PaymentCaptureService service, CanonicalCaptureReplayRepository replay,
            ObjectMapper json, Validator validator, CanonicalCaptureHttpFacade canonicalHttp) {
        this.service = service;
        this.replay = replay;
        this.json = json;
        this.validator = validator;
        this.canonicalHttp = canonicalHttp;
    }

    /** Test-only legacy constructor; production wiring uses the facade-aware constructor. */
    public PaymentController(PaymentCaptureService service, CanonicalCaptureReplayRepository replay,
            ObjectMapper json, Validator validator) {
        this(service, replay, json, validator, null);
    }

    @PostMapping("/captures")
    public Object capture(@RequestBody byte[] wire,
            @RequestHeader(PaymentOrderAuthentication.COMMAND) String command,
            @RequestHeader(PaymentOrderAuthentication.CORRELATION) String correlation,
            @RequestHeader("Idempotency-Key") String key) throws JsonProcessingException {
        var body = CanonicalCaptureCommand.readObject(wire);
        if (body.size() != LEGACY_CAPTURE_FIELDS.size()
                || LEGACY_CAPTURE_FIELDS.stream().anyMatch(field -> !body.has(field))) {
            var capture = CanonicalCaptureCommand.parse(body, command, correlation, key);
            return canonicalHttp == null
                    ? replay.replayForAuthenticatedOrder(capture).orElseThrow(() ->
                            new PaymentException(503, "SERVICE_UNAVAILABLE",
                                    "Canonical Capture authority is unavailable"))
                    : canonicalHttp.capture(capture);
        }
        var request = json.treeToValue(body, CaptureRequest.class);
        var violations = validator.validate(request);
        if (!violations.isEmpty()) {
            throw new ConstraintViolationException(violations);
        }
        if (!command.equals(request.commandId()) || !correlation.equals(request.correlationId())) {
            throw new PaymentException(400, "HEADER_BODY_MISMATCH", "Tracing headers do not match the body");
        }
        return service.capture(request, key);
    }

    @GetMapping("/{paymentId}")
    public Object byPaymentId(@PathVariable String paymentId) {
        var canonical = replay.queryByPaymentIdForAuthenticatedOrder(paymentId);
        return canonical.isPresent() ? canonical.get() : service.getByPaymentId(paymentId);
    }

    @GetMapping("/by-idempotency-key/{key}")
    public Object byIdempotencyKey(@PathVariable String key) {
        var canonical = replay.queryByKeyForAuthenticatedOrder(key);
        return canonical.isPresent() ? canonical.get() : service.getByIdempotencyKey(key);
    }
}
