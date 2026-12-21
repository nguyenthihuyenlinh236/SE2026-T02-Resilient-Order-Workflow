package com.example.orderworkflow.payment.repository;

import com.example.orderworkflow.payment.service.PaymentException;
import com.example.orderworkflow.payment.service.PaymentOrderGateClient.AcceptedDecision;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The caller holds the matching Obligation lock through commit. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentClosureBindings {
    public record Binding(String closureId, UUID closureIntent, UUID closureCommand,
            UUID originalIntent, UUID originalCommand, String orderId, UUID obligationId,
            UUID attemptId, String owner, String originalKey, String closureKey, String originalHash,
            String closureHash) {}

    private final JdbcTemplate jdbc;

    public PaymentClosureBindings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean matchesExisting(Binding b) {
        var rows = jdbc.query("""
                SELECT * FROM payment_closure_bindings
                WHERE closure_id=? OR closure_intent_id=? OR closure_command_id=?
                    OR original_intent_id=? OR original_command_id=? OR closure_key=?
                """, (r, n) -> new Binding(r.getString("closure_id"),
                r.getObject("closure_intent_id", UUID.class), r.getObject("closure_command_id", UUID.class),
                r.getObject("original_intent_id", UUID.class), r.getObject("original_command_id", UUID.class),
                r.getString("order_id"), r.getObject("obligation_id", UUID.class),
                r.getObject("attempt_id", UUID.class), r.getString("owner_principal_id"),
                r.getString("original_key"), r.getString("closure_key"),
                r.getString("original_hash"), r.getString("closure_hash")),
                b.closureId(), b.closureIntent(), b.closureCommand(), b.originalIntent(),
                b.originalCommand(), b.closureKey());
        if (rows.isEmpty()) return false;
        if (rows.size() != 1 || !rows.get(0).equals(b)) {
            throw new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Closure binding mismatch");
        }
        return true;
    }

    public void bindNew(Binding b) {
        if (matchesExisting(b)) return;
        var legacy = jdbc.queryForList("""
                SELECT closure_id=? AND idempotency_key=? AND obligation_id=? AND operation='CAPTURE'
                    AND attempt_id=? AND command_id=? AND request_hash=? AS exact_identity
                FROM closure_journal
                WHERE closure_id=? OR idempotency_key=? OR command_id=?
                    OR (obligation_id=? AND attempt_id=?)
                """, Boolean.class, b.closureId(), b.closureKey(), b.obligationId(), b.attemptId(),
                b.originalCommand(), b.closureHash(), b.closureId(), b.closureKey(), b.originalCommand(),
                b.obligationId(), b.attemptId());
        if (legacy.contains(false)) {
            throw new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "Historical Closure identity mismatch");
        }
        if (!legacy.isEmpty()) {
            throw new PaymentException(503, "SERVICE_UNAVAILABLE", "Historical Closure binding cannot be verified");
        }
        jdbc.update("""
                INSERT INTO payment_closure_bindings
                    (closure_id,closure_intent_id,closure_command_id,original_intent_id,original_command_id,
                     order_id,obligation_id,attempt_id,owner_principal_id,original_key,closure_key,original_hash,closure_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, b.closureId(), b.closureIntent(), b.closureCommand(), b.originalIntent(), b.originalCommand(),
                b.orderId(), b.obligationId(), b.attemptId(), b.owner(), b.originalKey(), b.closureKey(),
                b.originalHash(), b.closureHash());
    }

    public void appendDecision(Binding b, BigInteger version, AcceptedDecision accepted) {
        if (!matchesExisting(b)) throw new IllegalStateException("Missing Closure binding");
        jdbc.update("""
                INSERT INTO payment_closure_decisions
                    (closure_id,original_intent_id,resource_version,invocation_id,target_transaction_id,
                     decision_id,generation,decided_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, b.closureId(), b.originalIntent(), new BigDecimal(version), accepted.invocationId(),
                accepted.targetTransactionId().toString(), accepted.decisionId(), accepted.generation(),
                Timestamp.from(accepted.decidedAt()));
    }
}
