CREATE TABLE inventory_journal_proof_history (
    operation_id UUID PRIMARY KEY REFERENCES inventory_operations(operation_id),
    intent_id UUID NOT NULL,
    command_id UUID NOT NULL,
    operation VARCHAR(32) NOT NULL CHECK (operation IN ('RESERVE', 'COMMIT')),
    reservation_id VARCHAR(128) NOT NULL,
    resource_version NUMERIC NOT NULL CHECK (
        resource_version >= 1 AND resource_version < 1e64 AND scale(resource_version) = 0
    ),
    evidence_id VARCHAR(128) NOT NULL UNIQUE,
    observed_at TIMESTAMPTZ NOT NULL,
    evidence_hash VARCHAR(64) NOT NULL CHECK (evidence_hash ~ '^[0-9a-f]{64}$'),
    result JSONB NOT NULL CHECK (jsonb_typeof(result) = 'object'),
    UNIQUE (intent_id, resource_version),
    -- This table lives in the Inventory owner DB and contains only Inventory proofs.
    UNIQUE (operation, reservation_id, resource_version)
);

CREATE FUNCTION reject_inventory_journal_proof_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Inventory journal proof history is append-only' USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER inventory_journal_proof_history_append_only
    BEFORE UPDATE OR DELETE ON inventory_journal_proof_history
    FOR EACH ROW EXECUTE FUNCTION reject_inventory_journal_proof_change();
