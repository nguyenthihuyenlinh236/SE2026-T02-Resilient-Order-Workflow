package com.example.orderworkflow.inventory;

import org.springframework.jdbc.core.JdbcTemplate;

/** Privileged reset in the disposable PostgreSQL test container only. */
final class InventoryProofFixtureReset {
    private InventoryProofFixtureReset() {}

    static void clear(JdbcTemplate jdbc) {
        jdbc.execute("""
                DO $$
                BEGIN
                    IF to_regclass('inventory_proof_versions') IS NOT NULL THEN
                        ALTER TABLE inventory_proof_versions DISABLE TRIGGER inventory_proof_versions_immutable;
                        ALTER TABLE inventory_closure_proof_versions DISABLE TRIGGER inventory_closure_proof_versions_immutable;
                        TRUNCATE inventory_proof_versions, inventory_closure_proof_versions;
                        ALTER TABLE inventory_closure_proof_versions ENABLE TRIGGER inventory_closure_proof_versions_immutable;
                        ALTER TABLE inventory_proof_versions ENABLE TRIGGER inventory_proof_versions_immutable;
                    END IF;
                END;
                $$
                """);
    }
}
