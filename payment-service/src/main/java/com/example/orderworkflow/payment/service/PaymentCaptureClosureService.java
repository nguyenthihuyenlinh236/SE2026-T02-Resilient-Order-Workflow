package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.PaymentClosureBindings;
import com.example.orderworkflow.payment.repository.PaymentClosureBindings.Binding;
import com.example.orderworkflow.payment.repository.PaymentClosureStore;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Internal entry point after authenticated request validation. */
@Service
public class PaymentCaptureClosureService {
    private final JdbcTemplate jdbc;
    private final PaymentEffectRepository effects;
    private final PaymentClosureBindings bindings;
    private final PaymentClosureStore store;
    private final PaymentOrderGateClient gate;

    public PaymentCaptureClosureService(JdbcTemplate jdbc, PaymentEffectRepository effects,
            PaymentClosureBindings bindings, PaymentClosureStore store, PaymentOrderGateClient gate) {
        this.jdbc = jdbc;
        this.effects = effects;
        this.bindings = bindings;
        this.store = store;
        this.gate = gate;
    }

    @Transactional(readOnly = true, timeout = 2)
    public JsonNode read(String closureId) {
        var rows = jdbc.queryForList("""
                SELECT b.original_intent_id,b.original_command_id,p.resource_version
                FROM payment_closure_bindings b
                JOIN payment_closure_proof_history p ON p.intent_id=b.original_intent_id
                    AND p.command_id=b.original_command_id
                WHERE b.closure_id=? ORDER BY p.resource_version DESC LIMIT 1
                """, closureId);
        if (rows.isEmpty()) {
            if (!jdbc.queryForList("SELECT closure_id FROM closure_journal WHERE closure_id=?", closureId).isEmpty()) {
                throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Closure proof cannot be verified");
            }
            throw new PaymentException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "Closure journal not found");
        }
        var row = rows.get(0);
        return effects.findExactProof((UUID) row.get("original_intent_id"),
                ((BigDecimal) row.get("resource_version")).toBigIntegerExact(), "CAPTURE",
                (UUID) row.get("original_command_id")).orElseThrow(() ->
                        new PaymentException(503, "SERVICE_UNAVAILABLE", "Closure proof unavailable"));
    }

    @Transactional(timeoutString = "${payment.capture-closure.transaction-timeout-seconds:5}")
    public JsonNode close(Binding b, UUID claimToken, long generation, String correlationId) {
        effects.lockClosureScope(b.orderId(), b.obligationId(), b.owner(), b.attemptId());
        boolean existing = bindings.matchesExisting(b);
        if (existing) {
            var versions = jdbc.queryForList("""
                    SELECT p.resource_version FROM payment_closure_decisions d
                    JOIN payment_closure_proof_history p ON p.intent_id=d.original_intent_id
                        AND p.resource_version=d.resource_version
                    JOIN closure_journal j ON j.closure_id=d.closure_id
                    WHERE d.closure_id=? AND j.status IN ('EFFECT_FOUND','NO_EFFECT')
                    ORDER BY p.resource_version DESC LIMIT 1
                    """, BigDecimal.class, b.closureId());
            if (!versions.isEmpty()) {
                return effects.findExactProof(b.originalIntent(), versions.get(0).toBigIntegerExact(),
                        "CAPTURE", b.originalCommand()).orElseThrow();
            }
        } else {
            bindings.bindNew(b);
        }
        var rows = jdbc.queryForList("SELECT * FROM payment_attempts WHERE attempt_id=?", b.attemptId());
        String disposition = "NO_EFFECT";
        String effectId = null;
        if (!rows.isEmpty()) {
            var attempt = rows.get(0);
            if (!b.obligationId().equals(attempt.get("obligation_id"))
                    || !b.originalIntent().equals(attempt.get("intent_id"))
                    || !b.originalCommand().equals(attempt.get("command_id"))
                    || !b.originalHash().equals(attempt.get("payload_hash"))) {
                throw new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Original Attempt binding mismatch");
            }
            String status = (String) attempt.get("status");
            if ("SUCCEEDED".equals(status)) {
                disposition = "EFFECT_FOUND";
                effectId = (String) attempt.get("payment_id");
            } else if (!"FAILED".equals(status) || !"NO_DEBIT".equals(attempt.get("debit_evidence"))) {
                disposition = "EFFECT_UNRESOLVED";
            }
        }
        var accepted = gate.requireCaptureClosureAccepted(b.orderId(), b.closureIntent(), b.closureCommand(),
                b.attemptId(), b.originalHash(), b.closureHash(), claimToken, generation, correlationId);
        return store.append(b, accepted, disposition, effectId);
    }
}
