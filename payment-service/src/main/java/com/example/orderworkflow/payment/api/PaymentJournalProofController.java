package com.example.orderworkflow.payment.api;

import java.math.BigInteger;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PaymentJournalProofController {
    static final String PATH = "/internal/v1/journal-proofs/{intentId}/versions/{resourceVersion}";
    private static final Pattern UUID_WIRE = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,64}");
    private static final Set<String> OPERATIONS = Set.of("CAPTURE", "REFUND");

    private final PaymentEffectRepository effects;

    public PaymentJournalProofController(PaymentEffectRepository effects) {
        this.effects = effects;
    }

    @GetMapping(PATH)
    public JsonNode read(@PathVariable String intentId, @PathVariable String resourceVersion,
            HttpServletRequest request, @RequestBody(required = false) byte[] body) {
        var query = request.getParameterMap();
        var operation = query.get("operation");
        var command = query.get("commandId");
        if (!UUID_WIRE.matcher(intentId).matches() || !VERSION.matcher(resourceVersion).matches()
                || query.size() != 2 || operation == null || operation.length != 1 || !OPERATIONS.contains(operation[0])
                || command == null || command.length != 1 || !UUID_WIRE.matcher(command[0]).matches()
                || request.getHeader("Idempotency-Key") != null || (body != null && body.length != 0)) {
            throw new PaymentException(400, "VALIDATION_ERROR", "Invalid historical journal proof lookup");
        }
        try {
            return effects.findCaptureProof(UUID.fromString(intentId), new BigInteger(resourceVersion), operation[0],
                    UUID.fromString(command[0])).orElseThrow(() ->
                            new PaymentException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "No matching journal proof"));
        } catch (DataAccessException | TransactionException | IllegalStateException e) {
            throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Historical journal proof is unavailable");
        }
    }
}
