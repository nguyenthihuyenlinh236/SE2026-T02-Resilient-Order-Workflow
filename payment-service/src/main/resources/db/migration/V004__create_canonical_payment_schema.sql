CREATE TABLE mock_accounts (
    account_id VARCHAR(128) PRIMARY KEY,
    principal_id VARCHAR(128) NOT NULL UNIQUE,
    currency VARCHAR(3) NOT NULL CHECK (currency = 'VND'),
    balance NUMERIC(19,2) NOT NULL CHECK (balance >= 0 AND balance <> 'NaN'::numeric),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (account_id, principal_id, currency)
);

CREATE TABLE payment_obligations (
    obligation_id UUID PRIMARY KEY,
    order_id VARCHAR(128) NOT NULL UNIQUE,
    owner_principal_id VARCHAR(128) NOT NULL,
    account_id VARCHAR(128),
    amount NUMERIC(19,2) CHECK (amount > 0 AND amount <> 'NaN'::numeric),
    currency VARCHAR(3),
    successful_attempt_id UUID,
    successful_attempt_status VARCHAR(32) GENERATED ALWAYS AS ('SUCCEEDED'::varchar(32)) STORED,
    status VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    CONSTRAINT payment_obligation_shape CHECK (
        (status = 'GUARD_ONLY' AND account_id IS NULL AND amount IS NULL
            AND currency IS NULL AND successful_attempt_id IS NULL)
        OR (status = 'ACTIVE' AND account_id IS NOT NULL AND amount IS NOT NULL AND currency IS NOT NULL)
    ),
    FOREIGN KEY (account_id, owner_principal_id, currency)
        REFERENCES mock_accounts(account_id, principal_id, currency),
    UNIQUE (obligation_id, amount, currency),
    UNIQUE (obligation_id, account_id, amount, currency),
    UNIQUE (obligation_id, successful_attempt_id)
);

CREATE TABLE payment_attempts (
    attempt_id UUID PRIMARY KEY,
    payment_id VARCHAR(128) NOT NULL UNIQUE,
    obligation_id UUID NOT NULL,
    ordinal INTEGER NOT NULL CHECK (ordinal > 0),
    command_id UUID NOT NULL UNIQUE,
    intent_id UUID NOT NULL UNIQUE,
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version VARCHAR(64) NOT NULL,
    amount NUMERIC(19,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'IN_PROGRESS',
    reason_code VARCHAR(128),
    retryable BOOLEAN NOT NULL DEFAULT FALSE,
    debit_evidence VARCHAR(16),
    mock_transaction_id UUID UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    completed_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    CONSTRAINT payment_attempt_outcome CHECK (
        (status = 'SUCCEEDED' AND debit_evidence IS NOT DISTINCT FROM 'POSTED'
            AND completed_at IS NOT NULL AND NOT retryable)
        OR (status = 'FAILED' AND debit_evidence IS NOT DISTINCT FROM 'NO_DEBIT'
            AND completed_at IS NOT NULL AND reason_code IS NOT NULL)
        OR (status IN ('IN_PROGRESS', 'UNKNOWN') AND debit_evidence IS NULL
            AND completed_at IS NULL AND NOT retryable)
    ),
    FOREIGN KEY (obligation_id, amount, currency)
        REFERENCES payment_obligations(obligation_id, amount, currency),
    UNIQUE (obligation_id, ordinal),
    UNIQUE (obligation_id, attempt_id, status)
);

ALTER TABLE payment_obligations ADD CONSTRAINT payment_successful_attempt_fk
    FOREIGN KEY (obligation_id, successful_attempt_id, successful_attempt_status)
    REFERENCES payment_attempts(obligation_id, attempt_id, status);

CREATE TABLE refund_obligations (
    refund_id VARCHAR(128) PRIMARY KEY,
    obligation_id UUID NOT NULL,
    successful_attempt_id UUID NOT NULL UNIQUE,
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version VARCHAR(64) NOT NULL,
    reason VARCHAR(32) NOT NULL CHECK (reason IN ('ORDER_FAILED', 'ORDER_EXPIRED', 'LATE_CAPTURE')),
    reason_code VARCHAR(128),
    amount NUMERIC(19,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'IN_PROGRESS',
    manual_intervention BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    completed_at TIMESTAMPTZ,
    CONSTRAINT refund_outcome CHECK (
        (status = 'SUCCEEDED' AND completed_at IS NOT NULL AND NOT manual_intervention)
        OR (status = 'FAILED' AND completed_at IS NOT NULL AND manual_intervention AND reason_code IS NOT NULL)
        OR (status IN ('IN_PROGRESS', 'UNKNOWN') AND completed_at IS NULL AND NOT manual_intervention)
    ),
    FOREIGN KEY (obligation_id, successful_attempt_id)
        REFERENCES payment_obligations(obligation_id, successful_attempt_id),
    FOREIGN KEY (obligation_id, amount, currency)
        REFERENCES payment_obligations(obligation_id, amount, currency),
    UNIQUE (obligation_id, refund_id, status)
);

CREATE TABLE payment_ledger (
    ledger_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id VARCHAR(128) NOT NULL,
    obligation_id UUID NOT NULL,
    attempt_id UUID,
    refund_id VARCHAR(128),
    direction VARCHAR(6) NOT NULL,
    source_status VARCHAR(32) GENERATED ALWAYS AS ('SUCCEEDED'::varchar(32)) STORED,
    status VARCHAR(16) NOT NULL DEFAULT 'POSTED' CHECK (status = 'POSTED'),
    amount NUMERIC(19,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    operation_key VARCHAR(512) NOT NULL UNIQUE,
    posted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT payment_ledger_source CHECK (
        (direction = 'DEBIT' AND attempt_id IS NOT NULL AND refund_id IS NULL)
        OR (direction = 'CREDIT' AND refund_id IS NOT NULL AND attempt_id IS NULL)
    ),
    FOREIGN KEY (obligation_id, account_id, amount, currency)
        REFERENCES payment_obligations(obligation_id, account_id, amount, currency),
    FOREIGN KEY (obligation_id, attempt_id, source_status)
        REFERENCES payment_attempts(obligation_id, attempt_id, status) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (obligation_id, refund_id, source_status)
        REFERENCES refund_obligations(obligation_id, refund_id, status) DEFERRABLE INITIALLY DEFERRED,
    UNIQUE (obligation_id, attempt_id, direction),
    UNIQUE (refund_id)
);

CREATE UNIQUE INDEX payment_ledger_one_debit_per_obligation
    ON payment_ledger(obligation_id) WHERE direction = 'DEBIT';

-- A Refund must reference the actual debit as well as the successful Attempt pointer.
ALTER TABLE refund_obligations
    ADD COLUMN debit_direction VARCHAR(6) GENERATED ALWAYS AS ('DEBIT'::varchar(6)) STORED,
    ADD CONSTRAINT refund_posted_debit_fk FOREIGN KEY (obligation_id, successful_attempt_id, debit_direction)
        REFERENCES payment_ledger(obligation_id, attempt_id, direction);

CREATE FUNCTION reject_payment_history_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Payment history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER payment_ledger_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_ledger
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();

CREATE TABLE operation_journal (
    journal_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_service VARCHAR(128) NOT NULL CHECK (owner_service = 'payment-service'),
    operation VARCHAR(24) NOT NULL,
    command_id UUID NOT NULL,
    intent_id UUID NOT NULL,
    target_transaction_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    request_hash CHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version VARCHAR(64) NOT NULL,
    response_snapshot JSONB NOT NULL,
    final_status VARCHAR(32) NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (owner_service, operation, command_id, target_transaction_id)
);

CREATE TRIGGER payment_operation_journal_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON operation_journal
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();

CREATE TABLE closure_journal (
    closure_id VARCHAR(128) PRIMARY KEY,
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    obligation_id UUID NOT NULL REFERENCES payment_obligations(obligation_id),
    operation VARCHAR(24) NOT NULL CHECK (operation = 'CAPTURE'),
    attempt_id UUID NOT NULL,
    command_id UUID NOT NULL,
    request_hash CHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    status VARCHAR(32) NOT NULL,
    effect_id VARCHAR(128),
    reason_code VARCHAR(128),
    closed_at TIMESTAMPTZ,
    CONSTRAINT payment_closure_outcome CHECK (
        (status = 'EFFECT_FOUND' AND effect_id IS NOT NULL AND closed_at IS NOT NULL)
        OR (status = 'NO_EFFECT' AND effect_id IS NULL AND closed_at IS NOT NULL)
        OR (status = 'EFFECT_UNRESOLVED' AND effect_id IS NULL AND closed_at IS NULL)
    ),
    UNIQUE (closure_id, obligation_id, operation, attempt_id, command_id, request_hash, status)
);

-- A closure may beat the Capture, so attempt_id intentionally has no Attempt FK here.
CREATE TABLE closure_tombstones (
    closure_id VARCHAR(128) PRIMARY KEY,
    obligation_id UUID NOT NULL REFERENCES payment_obligations(obligation_id),
    operation VARCHAR(24) NOT NULL CHECK (operation = 'CAPTURE'),
    attempt_id UUID NOT NULL,
    command_id UUID NOT NULL,
    request_hash CHAR(64) NOT NULL,
    closure_status VARCHAR(32) GENERATED ALWAYS AS ('NO_EFFECT'::varchar(32)) STORED,
    closed_generation BIGINT NOT NULL CHECK (closed_generation > 0),
    no_effect_at TIMESTAMPTZ NOT NULL,
    UNIQUE (obligation_id, operation, attempt_id, command_id),
    FOREIGN KEY (closure_id, obligation_id, operation, attempt_id, command_id, request_hash, closure_status)
        REFERENCES closure_journal(closure_id, obligation_id, operation, attempt_id, command_id, request_hash, status)
);

CREATE TRIGGER payment_closure_tombstones_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON closure_tombstones
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();

CREATE TRIGGER payment_attempts_final_immutable
BEFORE UPDATE OR DELETE ON payment_attempts
FOR EACH ROW WHEN (OLD.status IN ('SUCCEEDED', 'FAILED'))
EXECUTE FUNCTION reject_payment_history_change();

CREATE TRIGGER refund_obligations_final_immutable
BEFORE UPDATE OR DELETE ON refund_obligations
FOR EACH ROW WHEN (OLD.status IN ('SUCCEEDED', 'FAILED'))
EXECUTE FUNCTION reject_payment_history_change();

CREATE TRIGGER payment_closure_final_immutable
BEFORE UPDATE OR DELETE ON closure_journal
FOR EACH ROW WHEN (OLD.status IN ('NO_EFFECT', 'EFFECT_FOUND'))
EXECUTE FUNCTION reject_payment_history_change();
