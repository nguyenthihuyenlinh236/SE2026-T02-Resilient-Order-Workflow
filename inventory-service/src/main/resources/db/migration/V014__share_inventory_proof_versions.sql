-- Install the index and both write paths atomically with respect to V009 writers.
LOCK TABLE inventory_journal_proof_history IN SHARE ROW EXCLUSIVE MODE;
CREATE TABLE inventory_proof_versions (
    intent_id UUID NOT NULL,
    command_id UUID NOT NULL,
    operation VARCHAR(32) NOT NULL,
    resource_id VARCHAR(128) NOT NULL,
    resource_version NUMERIC NOT NULL CHECK
        (resource_version >= 1 AND resource_version < 1e64 AND scale(resource_version) = 0),
    evidence_id VARCHAR(128) NOT NULL UNIQUE,
    PRIMARY KEY (intent_id, resource_version),
    UNIQUE (operation, resource_id, resource_version)
);

-- Index only facts already recorded in immutable normal proof rows.
INSERT INTO inventory_proof_versions
SELECT intent_id, command_id, operation, reservation_id, resource_version, evidence_id
FROM inventory_journal_proof_history;

CREATE FUNCTION inventory_index_normal_proof() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO inventory_proof_versions VALUES
        (NEW.intent_id, NEW.command_id, NEW.operation, NEW.reservation_id, NEW.resource_version, NEW.evidence_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER inventory_index_normal_proof AFTER INSERT ON inventory_journal_proof_history
    FOR EACH ROW EXECUTE FUNCTION inventory_index_normal_proof();

CREATE TRIGGER inventory_proof_versions_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON inventory_proof_versions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_inventory_journal_proof_change();

CREATE TABLE inventory_closure_proof_versions (
    closure_id VARCHAR(128) NOT NULL REFERENCES inventory_closure_bindings(closure_id),
    resource_version NUMERIC NOT NULL,
    evidence_id VARCHAR(128) NOT NULL UNIQUE,
    invocation_id UUID NOT NULL UNIQUE,
    target_transaction_id VARCHAR(128) NOT NULL CHECK (target_transaction_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    decision_id UUID NOT NULL UNIQUE,
    decided_at TIMESTAMPTZ NOT NULL,
    generation BIGINT NOT NULL CHECK (generation > 0),
    snapshot JSONB NOT NULL CHECK (jsonb_typeof(snapshot) = 'object'),
    UNIQUE (closure_id, target_transaction_id),
    PRIMARY KEY (closure_id, resource_version)
);

CREATE FUNCTION inventory_index_closure_proof() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO inventory_proof_versions
    SELECT original_intent_id, original_command_id, operation, resource_id, NEW.resource_version, NEW.evidence_id
    FROM inventory_closure_bindings WHERE closure_id = NEW.closure_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER inventory_index_closure_proof AFTER INSERT ON inventory_closure_proof_versions
    FOR EACH ROW EXECUTE FUNCTION inventory_index_closure_proof();
CREATE TRIGGER inventory_closure_proof_versions_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON inventory_closure_proof_versions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_inventory_journal_proof_change();
