CREATE TABLE payment_closure_bindings (
    closure_id VARCHAR(128) PRIMARY KEY,
    closure_intent_id UUID NOT NULL UNIQUE,
    closure_command_id UUID NOT NULL UNIQUE,
    original_intent_id UUID NOT NULL UNIQUE,
    original_command_id UUID NOT NULL,
    order_id VARCHAR(128) NOT NULL,
    obligation_id UUID NOT NULL REFERENCES payment_obligations(obligation_id),
    attempt_id UUID NOT NULL,
    owner_principal_id VARCHAR(128) NOT NULL,
    original_key VARCHAR(512) NOT NULL,
    closure_key VARCHAR(512) NOT NULL UNIQUE,
    original_hash CHAR(64) NOT NULL CHECK (original_hash ~ '^[0-9a-f]{64}$'),
    closure_hash CHAR(64) NOT NULL CHECK (closure_hash ~ '^[0-9a-f]{64}$'),
    CHECK (closure_intent_id <> original_intent_id AND closure_command_id <> original_command_id),
    CHECK (original_key = 'payment:capture:' || obligation_id || ':' || attempt_id || ':v1'),
    CHECK (closure_key = 'closure:payment-service:CAPTURE:' || original_command_id || ':' || attempt_id || ':v1'),
    UNIQUE (closure_id, original_intent_id)
);
CREATE TABLE payment_closure_decisions (
    closure_id VARCHAR(128) NOT NULL,
    original_intent_id UUID NOT NULL,
    resource_version NUMERIC NOT NULL,
    invocation_id UUID NOT NULL UNIQUE,
    target_transaction_id VARCHAR(128) NOT NULL,
    decision_id UUID NOT NULL UNIQUE,
    generation BIGINT NOT NULL CHECK (generation > 0),
    decided_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (original_intent_id, resource_version),
    UNIQUE (closure_id, target_transaction_id),
    FOREIGN KEY (closure_id, original_intent_id)
        REFERENCES payment_closure_bindings(closure_id, original_intent_id),
    FOREIGN KEY (original_intent_id, resource_version)
        REFERENCES payment_closure_proof_history(intent_id, resource_version)
);
CREATE TRIGGER payment_closure_bindings_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_closure_bindings
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
CREATE TRIGGER payment_closure_decisions_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_closure_decisions
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
