CREATE TABLE payment_journal_proof_history (
    journal_id UUID PRIMARY KEY REFERENCES operation_journal(journal_id),
    intent_id UUID NOT NULL,
    command_id UUID NOT NULL,
    operation VARCHAR(24) NOT NULL CHECK (operation = 'CAPTURE'),
    attempt_id UUID NOT NULL REFERENCES payment_attempts(attempt_id),
    resource_version NUMERIC NOT NULL CHECK (
        resource_version >= 1 AND resource_version < 1e64 AND scale(resource_version) = 0
    ),
    evidence_id VARCHAR(128) NOT NULL UNIQUE,
    observed_at TIMESTAMPTZ NOT NULL,
    evidence_hash CHAR(64) NOT NULL CHECK (evidence_hash ~ '^[0-9a-f]{64}$'),
    result JSONB NOT NULL CHECK (jsonb_typeof(result) = 'object'),
    UNIQUE (intent_id, resource_version),
    -- Payment is the only source service in this owner database.
    UNIQUE (operation, attempt_id, resource_version)
);

CREATE TRIGGER payment_journal_proof_history_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_journal_proof_history
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
