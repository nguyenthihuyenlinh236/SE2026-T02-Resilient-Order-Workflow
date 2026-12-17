CREATE TABLE payment_evidence_delivery (
    journal_id UUID PRIMARY KEY REFERENCES payment_journal_proof_history(journal_id) ON DELETE RESTRICT,
    correlation_id VARCHAR(128) NOT NULL,
    state VARCHAR(16) NOT NULL,
    next_action VARCHAR(4),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    next_attempt_at TIMESTAMPTZ,
    attempt_count BIGINT NOT NULL DEFAULT 0,
    last_attempt_at TIMESTAMPTZ,
    claim_token UUID,
    lease_until TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    confirmation_source VARCHAR(4),
    receipt_disposition VARCHAR(16),
    receipt_received_at TIMESTAMPTZ,
    last_failure_code VARCHAR(32),

    CONSTRAINT evidence_delivery_correlation CHECK (correlation_id COLLATE "C" ~ '^[!-~]{1,128}$'),
    CONSTRAINT evidence_delivery_state CHECK (state IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'HELD')),
    CONSTRAINT evidence_delivery_attempt CHECK (
        attempt_count >= 0 AND (attempt_count > 0) = (last_attempt_at IS NOT NULL)
        AND (state = 'PENDING' OR attempt_count > 0)
    ),
    CONSTRAINT evidence_delivery_claim CHECK ((state = 'IN_FLIGHT') = (claim_token IS NOT NULL)),
    CONSTRAINT evidence_delivery_lease CHECK ((state = 'IN_FLIGHT') = (lease_until IS NOT NULL)),
    CONSTRAINT evidence_delivery_due CHECK ((state = 'PENDING') = (next_attempt_at IS NOT NULL)),
    CONSTRAINT evidence_delivery_action CHECK (
        (state <> 'DELIVERED') = (next_action IS NOT NULL)
        AND (next_action IS NULL OR next_action IN ('POST', 'GET'))
    ),
    CONSTRAINT evidence_delivery_completion CHECK (
        (state = 'DELIVERED') = (completed_at IS NOT NULL)
        AND (state = 'DELIVERED') = (confirmation_source IS NOT NULL)
        AND (state = 'DELIVERED') = (receipt_received_at IS NOT NULL)
    ),
    CONSTRAINT evidence_delivery_receipt CHECK ((
        (confirmation_source IS NULL AND receipt_disposition IS NULL)
        OR (confirmation_source = 'POST' AND receipt_disposition IN ('ACCEPTED', 'DUPLICATE', 'STALE'))
        OR (confirmation_source = 'GET' AND receipt_disposition IS NULL)
    ) IS TRUE),
    CONSTRAINT evidence_delivery_hold CHECK (state <> 'HELD' OR last_failure_code IS NOT NULL),
    CONSTRAINT evidence_delivery_failure_code CHECK (last_failure_code IN (
        'LOCAL_PROOF_MISMATCH', 'POST_INVALID_REQUEST', 'POST_UNAUTHENTICATED', 'POST_FORBIDDEN',
        'POST_BINDING_NOT_FOUND', 'POST_CONFLICT', 'POST_UNCERTAIN',
        'GET_UNCONFIRMED', 'GET_INVALID_PROOF', 'GET_CLIENT_ERROR'
    ))
);

CREATE INDEX payment_evidence_delivery_due_idx
    ON payment_evidence_delivery(next_attempt_at, journal_id) WHERE state = 'PENDING';

CREATE INDEX payment_evidence_delivery_expiry_idx
    ON payment_evidence_delivery(lease_until, journal_id) WHERE state = 'IN_FLIGHT';

CREATE FUNCTION reject_payment_evidence_delivery_identity_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.journal_id, NEW.correlation_id, NEW.created_at)
        IS DISTINCT FROM ROW(OLD.journal_id, OLD.correlation_id, OLD.created_at) THEN
        RAISE EXCEPTION 'Payment evidence delivery identity is immutable' USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_evidence_delivery_identity_immutable
    BEFORE UPDATE ON payment_evidence_delivery
    FOR EACH ROW EXECUTE FUNCTION reject_payment_evidence_delivery_identity_change();
