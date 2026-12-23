package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

@Service
public class CanonicalRefundHttpFacade {
    private final RefundCaptureBindingRepository bindings;
    private final RefundReplayRepository replay;
    private final RefundTransaction writer;
    private final Set<String> cohort;

    public CanonicalRefundHttpFacade(RefundCaptureBindingRepository bindings, RefundReplayRepository replay,
            RefundTransaction writer, Environment environment,
            @Value("${payment.refund.http.fixture-cohort:}") String refunds,
            @Value("${payment.capture.http.fixture-cohort:}") String captures) {
        this.bindings = bindings;
        this.replay = replay;
        this.writer = writer;
        cohort = environment.acceptsProfiles(Profiles.of("(integration | test | payment-evidence-it) & !prod & !production"))
                ? CanonicalCaptureHttpFacade.parseCohort(refunds) : Set.of();
        if (!CanonicalCaptureHttpFacade.parseCohort(captures).containsAll(cohort)) {
            throw new IllegalStateException("Refund cohort requires the matching Capture cohort");
        }
    }

    public JsonNode refund(CanonicalRefundCommand command) {
        var identity = command.identity();
        var binding = bindings.requireBinding(identity);
        var stored = replay.findReplay(identity, binding);
        if (stored.isPresent()) return stored.get();
        if (!cohort.contains(identity.orderId() + ":" + binding.successfulAttemptId())) {
            throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Refund writer is disabled");
        }
        return writer.execute(command, binding);
    }
}
