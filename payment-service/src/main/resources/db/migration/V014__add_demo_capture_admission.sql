-- Refs #66: bounded isolated-demo Capture admission.
-- Additive schema only. No session is provisioned by migration.
-- Existing static cohorts and historical proofs remain unchanged.

-- Exact identity targets for durable admission foreign keys.
ALTER TABLE payment_obligations
    ADD CONSTRAINT payment_demo_obligation_identity_unique
    UNIQUE (obligation_id, order_id, owner_principal_id);

ALTER TABLE payment_attempts
    ADD CONSTRAINT payment_demo_attempt_identity_unique
    UNIQUE (
        attempt_id, obligation_id, ordinal,
        intent_id, command_id, payload_hash
    );

ALTER TABLE payment_journal_proof_history
    ADD CONSTRAINT payment_demo_proof_identity_unique
    UNIQUE (
        journal_id, operation, attempt_id,
        intent_id, command_id
    );

CREATE TABLE payment_demo_sessions (
    session_id UUID PRIMARY KEY,
    singleton BOOLEAN NOT NULL DEFAULT TRUE
        UNIQUE CHECK (singleton),
    principal_id VARCHAR(128) NOT NULL CHECK (
        principal_id COLLATE "C" ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'
    ),
    max_attempts INTEGER NOT NULL CHECK (
        max_attempts BETWEEN 1 AND 100
    ),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (session_id, principal_id, max_attempts)
);

CREATE TRIGGER payment_demo_sessions_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_demo_sessions
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();

CREATE TABLE payment_demo_capture_admissions (
    session_id UUID NOT NULL,
    principal_id VARCHAR(128) NOT NULL,
    max_attempts INTEGER NOT NULL,
    admission_slot INTEGER NOT NULL,
    order_id VARCHAR(128) NOT NULL,
    obligation_id UUID NOT NULL,
    attempt_id UUID PRIMARY KEY,
    journal_id UUID NOT NULL UNIQUE,
    operation VARCHAR(24)
        GENERATED ALWAYS AS ('CAPTURE'::varchar(24)) STORED,
    intent_id UUID NOT NULL UNIQUE,
    command_id UUID NOT NULL UNIQUE,
    ordinal INTEGER NOT NULL CHECK (ordinal > 0),
    payload_hash CHAR(64) NOT NULL CHECK (
        payload_hash ~ '^[0-9a-f]{64}$'
    ),
    admitted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),

    CONSTRAINT payment_demo_admission_slot_range CHECK (
        admission_slot BETWEEN 1 AND max_attempts
    ),

    FOREIGN KEY (session_id, principal_id, max_attempts)
        REFERENCES payment_demo_sessions(
            session_id, principal_id, max_attempts
        ),

    FOREIGN KEY (
        attempt_id, obligation_id, ordinal,
        intent_id, command_id, payload_hash
    )
        REFERENCES payment_attempts(
            attempt_id, obligation_id, ordinal,
            intent_id, command_id, payload_hash
        )
        DEFERRABLE INITIALLY DEFERRED,

    FOREIGN KEY (obligation_id, order_id, principal_id)
        REFERENCES payment_obligations(
            obligation_id, order_id, owner_principal_id
        )
        DEFERRABLE INITIALLY DEFERRED,

    FOREIGN KEY (
        journal_id, operation, attempt_id,
        intent_id, command_id
    )
        REFERENCES payment_journal_proof_history(
            journal_id, operation, attempt_id,
            intent_id, command_id
        )
        DEFERRABLE INITIALLY DEFERRED,

    UNIQUE (session_id, admission_slot),
    UNIQUE (obligation_id, ordinal)
);

CREATE TRIGGER payment_demo_capture_admissions_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE
ON payment_demo_capture_admissions
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
