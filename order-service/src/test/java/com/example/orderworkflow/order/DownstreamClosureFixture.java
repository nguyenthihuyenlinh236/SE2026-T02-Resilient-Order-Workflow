package com.example.orderworkflow.order;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Only for old, isolated downstream state-machine tests with synthetic command hashes.
 * Model the upstream verifier's output explicitly. Never installed in runtime,
 * migration, Gate, intake or transport tests. Does not create a Gate decision.
 */
public final class DownstreamClosureFixture {
    private DownstreamClosureFixture() {}

    public static void observe(JdbcTemplate jdbc, UUID evidence) {
        if (jdbc.queryForObject("SELECT to_regclass('fixture_observations') IS NULL", Boolean.class)) {
            jdbc.execute("""
                    CREATE TABLE fixture_observations(evidence_id uuid PRIMARY KEY, intent_id uuid NOT NULL,
                        generation bigint NOT NULL)
                    """);
            jdbc.execute("ALTER VIEW covered_order_evidence RENAME TO runtime_covered_order_evidence");
            jdbc.execute("""
                    CREATE VIEW covered_order_evidence AS
                    SELECT * FROM runtime_covered_order_evidence
                    UNION ALL
                    SELECT e.* FROM verified_evidence e JOIN fixture_observations f USING(evidence_id,intent_id)
                    JOIN saga_intents i USING(intent_id)
                    WHERE e.status='NO_EFFECT' AND e.closure_closed_at IS NOT NULL AND e.closure_generation=f.generation
                      AND e.command_id=i.command_id AND e.command_payload_hash=i.payload_hash
                      AND f.generation>=COALESCE(i.dispatch_generation,i.issued_generation)
                      AND NOT EXISTS(SELECT FROM closure_dispatch_bindings b WHERE b.o_intent_id=e.intent_id)
                    """);
        }
        int inserted=jdbc.update("""
                INSERT INTO fixture_observations SELECT evidence_id,intent_id,closure_generation
                FROM verified_evidence WHERE evidence_id=? AND status='NO_EFFECT' AND payload='{}'::jsonb
                """,evidence);
        if (inserted!=1) throw new AssertionError("Expected one synthetic downstream observation");
    }
}
