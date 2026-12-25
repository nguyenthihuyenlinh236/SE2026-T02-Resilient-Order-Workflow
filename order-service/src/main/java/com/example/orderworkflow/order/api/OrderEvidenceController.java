package com.example.orderworkflow.order.api;

import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.security.ServicePrincipal;
import com.example.orderworkflow.order.service.OrderException;
import com.example.orderworkflow.order.service.OwnerJournalProofClient;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/saga/evidence")
public class OrderEvidenceController {
    private final OrderEvidenceIntake intake;
    private final OwnerJournalProofClient client;

    public OrderEvidenceController(OrderEvidenceIntake intake, OwnerJournalProofClient client) {
        this.intake = intake;
        this.client = client;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public OrderEvidenceIntake.Receipt post(@AuthenticationPrincipal ServicePrincipal principal,
            @RequestHeader("X-Command-Id") String command, @RequestHeader("X-Correlation-Id") String correlation,
            @RequestHeader("Idempotency-Key") List<String> keys, @RequestBody byte[] wire) {
        if (keys.size() != 1 || !keys.get(0).matches("[!-~]{1,512}")) {
            throw new OrderException(400, "VALIDATION_ERROR", "Expected one Evidence idempotency key");
        }
        return intake.intakeHttp(principal.serviceId(), keys.get(0), command, wire,
                facts -> client.read(facts, correlation));
    }

    @GetMapping(value = "/{evidenceId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public EvidenceResponse get(@AuthenticationPrincipal ServicePrincipal principal, @PathVariable String evidenceId) {
        var stored = intake.query(principal.serviceId(), evidenceId).orElseThrow(
                () -> new OrderException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "Evidence was not found"));
        return new EvidenceResponse(stored.envelope(), stored.receivedAt());
    }

    public record EvidenceResponse(ObjectNode evidence, Instant receivedAt) { }
}
