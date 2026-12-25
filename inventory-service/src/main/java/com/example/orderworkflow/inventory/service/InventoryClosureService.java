package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.repository.*;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Owner entry point for an authenticated, validated Closure. No HTTP activation. */
@Service
@ConditionalOnProperty(name="inventory.closure.owner-enabled", havingValue="true")
public class InventoryClosureService {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final JdbcTemplate jdbc;
    private final InventoryRepository repository;
    private final InventoryClosureBindings bindings;
    private final InventoryClosures closures;
    private final InventoryJournalProofs proofs;
    private final OrderGateClient gate;
    private final long lockTimeoutMs;

    public InventoryClosureService(JdbcTemplate jdbc, InventoryRepository repository,
            InventoryClosureBindings bindings, InventoryClosures closures, InventoryJournalProofs proofs,
            OrderGateClient gate, @Value("${INVENTORY_FORWARD_LOCK_TIMEOUT_MS:1500}") long lockTimeoutMs) {
        this.jdbc=jdbc; this.repository=repository; this.bindings=bindings;
        this.closures=closures; this.proofs=proofs; this.gate=gate;
        if (lockTimeoutMs < 1 || lockTimeoutMs > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid lock timeout");
        this.lockTimeoutMs=lockTimeoutMs;
    }

    private record Outcome(String status, String effect) {}

    @Transactional(propagation=Propagation.REQUIRES_NEW, timeout=5)
    public JsonNode close(Binding b, UUID claimToken, long generation, String correlationId) {
        repository.setLocalLockTimeout(lockTimeoutMs);
        repository.lockOrder(b.orderId());
        var original = new CommandIdentity(b.operation(), b.orderId(), b.resourceId(),
                b.originalCommandId().toString(), b.originalIntentId().toString(), b.originalKey(),
                b.originalHash(), b.hashVersion());
        boolean existing = bindings.matchesExisting(b);
        // Validate legacy identity before reading/replaying its journal.
        // New binding rolls back unless Gate and every owner write succeed.
        bindings.bindAccepted(b);
        var prior = closures.find(b.closureId(), original, b.closureHash());
        if (existing && prior.isPresent() && !"EFFECT_UNRESOLVED".equals(prior.get().snapshot().status())) {
            return latestProof(b);
        }
        Outcome outcome = observe(b);
        if (prior.isPresent() && "EFFECT_UNRESOLVED".equals(outcome.status())) {
            // A repeated unresolved read is not a new decision or dispatch authority.
            return latestProof(b);
        }
        var accepted = gate.requireClosureAccepted(b.orderId(), b.closureIntentId(), b.closureCommandId(),
                b.originalHash(), b.closureHash(), claimToken, generation, correlationId);
        if (accepted == null || accepted.generation() != generation) throw unavailable();
        Timestamp closed = "EFFECT_UNRESOLVED".equals(outcome.status()) ? null
                : jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        if (prior.isEmpty()) {
            jdbc.update("""
                INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                  intent_id,command_id,command_payload_hash,closure_request_hash,generation,status,effect_id,
                  closed_at,hash_schema_version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'canonical-v1')
                """, b.closureId(),b.closureKey(),b.orderId(),b.operation(),b.resourceId(),b.originalIntentId(),
                b.originalCommandId(),b.originalHash(),b.closureHash(),generation,outcome.status(),outcome.effect(),closed);
        } else {
            int changed=jdbc.update("""
                UPDATE inventory_closure_journal SET status=?,effect_id=?,closed_at=?,generation=?
                WHERE closure_id=? AND status='EFFECT_UNRESOLVED'
                """,outcome.status(),outcome.effect(),closed,generation,b.closureId());
            if (changed != 1) throw unavailable();
        }
        if ("NO_EFFECT".equals(outcome.status())) {
            jdbc.update("""
                INSERT INTO inventory_closure_tombstones(closure_id,order_id,operation,command_id,resource_id,
                  closed_generation,intent_id,command_payload_hash,closure_request_hash)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,b.closureId(),b.orderId(),b.operation(),b.originalCommandId(),b.resourceId(),generation,
                b.originalIntentId(),b.originalHash(),b.closureHash());
        }
        proofs.saveClosureProof(b,accepted);
        return latestProof(b);
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ,
            timeout = 5)
    public JsonNode read(String closureId) {
        var rows = jdbc.query("""
                SELECT closure_id, closure_intent_id, closure_command_id,
                       original_intent_id, original_command_id, order_id,
                       operation, resource_id, original_key, closure_key,
                       original_payload_hash, closure_request_hash,
                       hash_schema_version
                FROM inventory_closure_bindings
                WHERE closure_id = ?
                """, (rs, n) -> new Binding(
                        rs.getString("closure_id"),
                        rs.getObject("closure_intent_id", UUID.class),
                        rs.getObject("closure_command_id", UUID.class),
                        rs.getObject("original_intent_id", UUID.class),
                        rs.getObject("original_command_id", UUID.class),
                        rs.getString("order_id"),
                        rs.getString("operation"),
                        rs.getString("resource_id"),
                        rs.getString("original_key"),
                        rs.getString("closure_key"),
                        rs.getString("original_payload_hash"),
                        rs.getString("closure_request_hash"),
                        rs.getString("hash_schema_version")), closureId);

        if (rows.isEmpty()) {
            boolean historical = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM inventory_closure_journal
                        WHERE closure_id = ?
                    )
                    """, Boolean.class, closureId));

            if (historical) throw unavailable();

            throw new InventoryException(404, "INTENT_OR_RESOURCE_NOT_FOUND",
                    "Closure not found");
        }

        if (rows.size() != 1) throw unavailable();

        return latestProof(rows.get(0));
    }

    private JsonNode latestProof(Binding b) {
        // Current replay must agree with current journal state; historical GET is separate.
        var rows=jdbc.queryForList("""
            SELECT p.resource_version, p.evidence_id, p.generation,
                   v.evidence_id AS indexed_evidence
            FROM inventory_closure_proof_versions p
            LEFT JOIN inventory_proof_versions v
              ON v.intent_id=? AND v.resource_version=p.resource_version
             AND v.command_id=? AND v.operation=? AND v.resource_id=?
            WHERE p.closure_id=? ORDER BY p.resource_version DESC LIMIT 1
            """,b.originalIntentId(),b.originalCommandId(),b.operation(),b.resourceId(),b.closureId());
        if (rows.size()!=1) throw unavailable();
        var row=rows.get(0);
        if (!Objects.equals(row.get("evidence_id"),row.get("indexed_evidence"))) throw unavailable();
        try {
            var version=((BigDecimal)row.get("resource_version")).toBigIntegerExact();
            var proof=proofs.findExact(b.originalIntentId(),version,b.operation(),b.originalCommandId())
                    .orElseThrow(InventoryClosureService::unavailable);
            var original=new CommandIdentity(b.operation(),b.orderId(),b.resourceId(),
                    b.originalCommandId().toString(),b.originalIntentId().toString(),b.originalKey(),
                    b.originalHash(),b.hashVersion());
            var current=closures.find(b.closureId(),original,b.closureHash())
                    .orElseThrow(InventoryClosureService::unavailable);
            if (((Number)row.get("generation")).longValue()!=current.closure().generation()) throw unavailable();
            var expected=new com.example.orderworkflow.inventory.InventoryClosureProjection(original,
                    (String)row.get("evidence_id"),version,java.time.Instant.parse(proof.required("observedAt").asText()))
                    .closure(current);
            // Normalize Jackson integer node types through the same JSON read path as persisted proof.
            if (!JSON.readTree(expected.toString()).equals(proof)) throw unavailable();
            return proof;
        } catch (Exception invalidHistory) {
            throw unavailable();
        }
    }

    private Outcome observe(Binding b) {
        var rows=jdbc.queryForList("""
            SELECT * FROM inventory_operations WHERE idempotency_key=? OR intent_id=? OR command_id=?
                OR (order_id=? AND operation=?)
            """,b.originalKey(),b.originalIntentId().toString(),b.originalCommandId().toString(),b.orderId(),b.operation());
        if (rows.size()>1) throw conflict();
        if (!rows.isEmpty()) {
            var r=rows.get(0);
            if (r.get("intent_id")==null || r.get("command_id")==null
                    || !"canonical-v1".equals(r.get("hash_schema_version"))) throw unavailable();
            if (!Objects.equals(b.originalIntentId().toString(),r.get("intent_id").toString())
                    || !Objects.equals(b.originalCommandId().toString(),r.get("command_id").toString())
                    || !b.originalKey().equals(r.get("idempotency_key")) || !b.orderId().equals(r.get("order_id"))
                    || !b.operation().equals(r.get("operation")) || !b.originalHash().equals(r.get("payload_hash"))
                    || (!"CANCEL".equals(b.operation()) && !b.resourceId().equals(r.get("reservation_id")))) throw conflict();
            String status=(String)r.get("status");
            if ("RESERVE".equals(b.operation()) && "RESERVED".equals(status)) return new Outcome("EFFECT_FOUND",b.resourceId());
            if ("COMMIT".equals(b.operation()) && "COMMITTED".equals(status)) {
                String id=(String)r.get("commit_id");
                if (id==null || id.isBlank()) throw unavailable();
                return new Outcome("EFFECT_FOUND",id);
            }
            if ("CANCEL".equals(b.operation()) && "CANCELLATION_RECORDED".equals(status))
                return new Outcome("EFFECT_FOUND",b.orderId());
            if ("RESERVE".equals(b.operation()) && "REJECTED".equals(status)) return new Outcome("NO_EFFECT",null);
            return new Outcome("EFFECT_UNRESOLVED",null);
        }
        // No journal alone is insufficient: check domain state while holding the same
        // Order guard as every effect writer. Ambiguous legacy state remains unresolved.
        boolean domain=jdbc.queryForObject("""
            SELECT EXISTS(SELECT FROM reservations WHERE order_id=? OR reservation_id=?)
              OR EXISTS(SELECT FROM inventory_order_guards WHERE order_id=? AND cancellation_recorded)
            """,Boolean.class,b.orderId(),b.resourceId(),b.orderId());
        return new Outcome(domain ? "EFFECT_UNRESOLVED" : "NO_EFFECT",null);
    }

    private static InventoryException unavailable() {
        return new InventoryException(503,"SERVICE_UNAVAILABLE","Closure history cannot be verified");
    }
    private static InventoryException conflict() {
        return new InventoryException(409,"IDEMPOTENCY_KEY_CONFLICT","Original command identity mismatch");
    }
}
