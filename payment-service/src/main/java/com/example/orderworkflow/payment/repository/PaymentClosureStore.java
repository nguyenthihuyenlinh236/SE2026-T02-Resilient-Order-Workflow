package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.repository.PaymentClosureBindings.Binding;
import com.example.orderworkflow.payment.service.PaymentOrderGateClient.AcceptedDecision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentClosureStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final PaymentClosureBindings bindings;

    public PaymentClosureStore(JdbcTemplate jdbc, PaymentClosureBindings bindings) {
        this.jdbc = jdbc;
        this.bindings = bindings;
    }

    public JsonNode append(Binding b, AcceptedDecision accepted, String status, String effectId) {
        var prior = jdbc.queryForList("""
                SELECT intent_id, command_id, attempt_id, resource_version FROM payment_proof_versions
                WHERE intent_id=? OR attempt_id=? ORDER BY resource_version DESC
                """, b.originalIntent(), b.attemptId());
        for (var row : prior) {
            if (!b.originalIntent().equals(row.get("intent_id")) || !b.originalCommand().equals(row.get("command_id"))
                    || !b.attemptId().equals(row.get("attempt_id"))) {
                throw new IllegalStateException("Closure proof stream identity mismatch");
            }
        }
        BigInteger version = prior.isEmpty() ? BigInteger.ONE
                : ((BigDecimal) prior.get(0).get("resource_version")).toBigIntegerExact().add(BigInteger.ONE);
        Timestamp now = jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        Timestamp closed = "EFFECT_UNRESOLVED".equals(status) ? null : now;
        jdbc.update("""
                INSERT INTO closure_journal(closure_id,idempotency_key,obligation_id,operation,attempt_id,
                    command_id,request_hash,status,effect_id,closed_at)
                VALUES (?,?,?,'CAPTURE',?,?,?,?,?,?)
                ON CONFLICT (closure_id) DO UPDATE SET status=EXCLUDED.status,
                    effect_id=EXCLUDED.effect_id,closed_at=EXCLUDED.closed_at
                """, b.closureId(), b.closureKey(), b.obligationId(), b.attemptId(), b.originalCommand(),
                b.closureHash(), status, effectId, closed);
        if ("NO_EFFECT".equals(status)) {
            jdbc.update("""
                    INSERT INTO closure_tombstones(closure_id,obligation_id,operation,attempt_id,command_id,
                        request_hash,closed_generation,no_effect_at)
                    VALUES (?,?,'CAPTURE',?,?,?,?,?)
                    """, b.closureId(), b.obligationId(), b.attemptId(), b.originalCommand(), b.closureHash(),
                    accepted.generation(), closed);
        }
        var fields = new TreeMap<String,Object>();
        fields.put("evidenceId", UUID.randomUUID().toString());
        fields.put("sourceService", "payment-service");
        fields.put("orderId", b.orderId());
        fields.put("intentId", b.originalIntent().toString());
        fields.put("commandId", b.originalCommand().toString());
        fields.put("operation", "CAPTURE");
        fields.put("attemptId", b.attemptId().toString());
        fields.put("resourceId", null);
        fields.put("status", status);
        fields.put("reasonCode", null);
        fields.put("amount", null);
        fields.put("currency", null);
        fields.put("resourceVersion", version);
        fields.put("observedAt", now.toInstant().toString());
        fields.put("commandPayloadHash", b.originalHash());
        try {
            var proof = JSON.createObjectNode();
            fields.forEach((key,value) -> proof.set(key, JSON.valueToTree(value)));
            proof.put("evidenceHash", HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(fields))));
            proof.put("commandKey", b.originalKey()).putNull("result");
            proof.putObject("closure").put("closureId", b.closureId()).put("closureKey", b.closureKey())
                    .put("closureRequestHash", b.closureHash()).put("generation", accepted.generation())
                    .put("closedAt", closed == null ? null : closed.toInstant().toString()).put("effectId", effectId);
            proof.putNull("tombstone");
            if ("NO_EFFECT".equals(status)) {
                proof.putObject("tombstone").put("intentId", b.originalIntent().toString())
                        .put("commandId", b.originalCommand().toString()).put("attemptId", b.attemptId().toString())
                        .putNull("resourceId").put("commandPayloadHash", b.originalHash())
                        .put("closedGeneration", accepted.generation());
            }
            jdbc.update("""
                    INSERT INTO payment_closure_proof_history
                        (intent_id,command_id,attempt_id,resource_version,evidence_id,snapshot)
                    VALUES (?,?,?,?,?,CAST(? AS jsonb))
                    """, b.originalIntent(), b.originalCommand(), b.attemptId(), new BigDecimal(version),
                    fields.get("evidenceId"), proof.toString());
            bindings.appendDecision(b, version, accepted);
            // Match the JSON representation returned by historical GET after JSONB persistence.
            return JSON.readTree(proof.toString());
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Cannot serialize Closure proof", ex);
        }
    }
}
