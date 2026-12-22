LOCK TABLE payment_journal_proof_history IN SHARE ROW EXCLUSIVE MODE;

CREATE TABLE payment_proof_versions (
    intent_id UUID NOT NULL,
    command_id UUID NOT NULL,
    attempt_id UUID NOT NULL,
    resource_version NUMERIC NOT NULL CHECK
        (resource_version >= 1 AND resource_version < 1e64 AND scale(resource_version) = 0),
    evidence_id VARCHAR(128) NOT NULL UNIQUE,
    PRIMARY KEY (intent_id, resource_version),
    UNIQUE (attempt_id, resource_version)
);
-- Preserve immutable legacy facts without inventing Closure provenance.
INSERT INTO payment_proof_versions
SELECT intent_id, command_id, attempt_id, resource_version, evidence_id
FROM payment_journal_proof_history;

CREATE FUNCTION index_capture_proof_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO payment_proof_versions VALUES
        (NEW.intent_id, NEW.command_id, NEW.attempt_id, NEW.resource_version, NEW.evidence_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER index_capture_proof_version AFTER INSERT ON payment_journal_proof_history
FOR EACH ROW EXECUTE FUNCTION index_capture_proof_version();

-- Attempt identity is available before the local Attempt row exists.
CREATE TABLE payment_closure_proof_history (
    intent_id UUID NOT NULL,
    command_id UUID NOT NULL,
    attempt_id UUID NOT NULL,
    resource_version NUMERIC NOT NULL CHECK
        (resource_version >= 1 AND resource_version < 1e64 AND scale(resource_version) = 0),
    evidence_id VARCHAR(128) NOT NULL UNIQUE,
    snapshot JSONB NOT NULL CHECK (jsonb_typeof(snapshot) = 'object'),
    PRIMARY KEY (intent_id, resource_version),
    UNIQUE (attempt_id, resource_version)
);
CREATE FUNCTION index_closure_proof_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO payment_proof_versions VALUES
        (NEW.intent_id, NEW.command_id, NEW.attempt_id, NEW.resource_version, NEW.evidence_id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER index_closure_proof_version AFTER INSERT ON payment_closure_proof_history
FOR EACH ROW EXECUTE FUNCTION index_closure_proof_version();
CREATE TRIGGER payment_proof_versions_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_proof_versions
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
CREATE TRIGGER payment_closure_proof_history_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_closure_proof_history
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
