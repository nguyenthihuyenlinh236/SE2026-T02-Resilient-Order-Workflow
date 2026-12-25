-- Persist the verified destination journal identity alongside the evidence of
-- the original operation. Historical rows are retained without inventing proof.
ALTER TABLE verified_evidence
    ADD COLUMN closure_id VARCHAR(128),
    ADD COLUMN closure_key VARCHAR(512),
    ADD COLUMN closure_generation BIGINT,
    ADD COLUMN closure_closed_at TIMESTAMPTZ,
    ADD COLUMN closure_effect_id VARCHAR(128),
    ADD CONSTRAINT verified_evidence_closure_snapshot_valid CHECK (
        (closure_id IS NULL AND closure_key IS NULL AND closure_generation IS NULL
            AND closure_closed_at IS NULL AND closure_effect_id IS NULL)
        OR (closure_id IS NOT NULL AND closure_key IS NOT NULL AND closure_generation IS NOT NULL
            AND closure_generation > 0 AND (
                (status = 'EFFECT_UNRESOLVED' AND closure_closed_at IS NULL AND closure_effect_id IS NULL)
                OR (status = 'NO_EFFECT' AND closure_closed_at IS NOT NULL AND closure_effect_id IS NULL)
                OR (status = 'EFFECT_FOUND' AND closure_closed_at IS NOT NULL AND closure_effect_id IS NOT NULL)
            ))
    );

CREATE UNIQUE INDEX verified_evidence_final_closure_key
    ON verified_evidence(source_service, closure_key) WHERE closure_closed_at IS NOT NULL;
CREATE UNIQUE INDEX verified_evidence_final_closure_id
    ON verified_evidence(source_service, closure_id) WHERE closure_closed_at IS NOT NULL;
