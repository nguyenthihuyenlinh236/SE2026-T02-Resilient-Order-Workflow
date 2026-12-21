package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.repository.ClosureBindingLookup.Binding;
import com.example.orderworkflow.order.repository.ClosureBindingLookup.Target;
import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Called under the Order/Saga lock. No caller-supplied business payload. */
record ClosureHistory(JdbcTemplate jdbc, ObjectMapper json) {
    Binding load(UUID id, boolean byOriginal, boolean preparing) {
        var rows = jdbc.query("""
                SELECT * FROM closure_dispatch_bindings WHERE
                """ + (byOriginal ? "o_intent_id=?" : "c_intent_id=?"), (r,n) ->
                new Binding(r.getObject("c_intent_id",UUID.class), r.getObject("c_command_id",UUID.class),
                    r.getString("destination_service"), r.getString("closure_key"), r.getString("closure_request_hash"),
                    new Target(r.getString("closure_id"), r.getString("order_id"), r.getObject("o_intent_id",UUID.class),
                        r.getString("original_operation"), r.getObject("o_command_id",UUID.class),
                        r.getObject("attempt_id",UUID.class), r.getObject("obligation_id",UUID.class),
                        r.getString("resource_id"), r.getString("owner_principal_id"), r.getString("original_payload_hash"))), id);
        if (rows.size()!=1) throw new OrderException(404,"INTENT_OR_RESOURCE_NOT_FOUND","Closure binding unavailable");
        var b = rows.get(0);
        if (new ClosureBindingLookup(jdbc,json).match(b,preparing).isEmpty()
                || !jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM closure_dispatch_bindings b JOIN saga_intents i ON i.intent_id=b.o_intent_id
                      WHERE b.c_intent_id=? AND i.idempotency_key=b.original_key AND i.dispatch_generation IS NOT NULL)
                    """,Boolean.class,b.closureIntentId())) throw invalid();
        return b;
    }

    static OrderException invalid() {
        return new OrderException(400,"INVALID_PAYLOAD_HASH","Closure preimage mismatch");
    }

    boolean accepted(UUID c, long generation) {
        // A set membership test only. Only the owner's atomic journal can identify the winning transaction.
        return jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM closure_gate_bindings b JOIN gate_invocations g USING(invocation_id)
                    JOIN closure_dispatch_sends d ON d.c_intent_id=b.c_intent_id AND d.generation=g.generation
                    WHERE b.c_intent_id=? AND g.intent_id=b.c_intent_id AND g.generation=? AND g.decision='ACCEPTED')
                """,Boolean.class,c,generation);
    }

    boolean canSend(UUID c, long generation) {
        return jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM closure_dispatch_bindings b JOIN saga_intents i ON i.intent_id=b.o_intent_id
                    WHERE b.c_intent_id=? AND i.dispatch_generation<=?
                    AND NOT EXISTS (SELECT FROM verified_evidence e WHERE e.intent_id=i.intent_id
                        AND e.status NOT IN ('UNKNOWN','IN_PROGRESS','EFFECT_UNRESOLVED')))
                """, Boolean.class,c,generation);
    }
}
