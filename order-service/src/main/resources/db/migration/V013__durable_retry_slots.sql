-- Existing rows remain unenrolled. The Payment lookup counter is outside the bounded D-04 window.
ALTER TABLE saga_steps
    ADD COLUMN retry_revision bigint CHECK (retry_revision > 0),
    ADD COLUMN retry_generation bigint CHECK (retry_generation >= 0),
    ADD COLUMN retry_branch varchar(24),
    ADD COLUMN retry_phase varchar(32),
    ADD COLUMN retry_reason varchar(40),
    ADD COLUMN retry_config jsonb,
    ADD COLUMN retry_waiter uuid,
    ADD COLUMN retry_in_flight uuid,
    ADD COLUMN fast_query_count integer NOT NULL DEFAULT 0 CHECK (fast_query_count BETWEEN 0 AND 12),
    ADD COLUMN slow_query_count integer NOT NULL DEFAULT 0 CHECK (slow_query_count BETWEEN 0 AND 18),
    ADD COLUMN payment_lookup_count integer NOT NULL DEFAULT 0 CHECK (payment_lookup_count >= 0),
    ADD CONSTRAINT saga_steps_retry_metadata
        CHECK ((retry_revision IS NULL AND retry_config IS NULL AND retry_generation IS NULL
                    AND retry_branch IS NULL AND retry_phase IS NULL AND retry_reason IS NULL AND retry_waiter IS NULL
                    AND retry_in_flight IS NULL)
            OR (retry_revision IS NOT NULL AND retry_config IS NOT NULL AND retry_generation IS NOT NULL
                    AND retry_branch IS NOT NULL AND retry_reason IS NOT NULL
                    AND (retry_waiter IS NULL OR (retry_phase IS NOT NULL AND retry_in_flight IS NULL))
                    AND (retry_in_flight IS NULL OR retry_phase IS NULL))),
    ADD CONSTRAINT saga_steps_retry_due_time CHECK (retry_revision IS NULL OR (
        CASE retry_phase
            WHEN 'SEND' THEN next_attempt_at IS NOT NULL AND next_query_at IS NULL
            WHEN 'QUERY_BEFORE_RESEND' THEN next_attempt_at IS NULL AND next_query_at IS NOT NULL
            WHEN 'QUERY_EFFECT' THEN next_attempt_at IS NULL AND next_query_at IS NOT NULL
            WHEN 'PAYMENT_FAST_QUERY' THEN next_attempt_at IS NULL AND next_query_at IS NOT NULL AND unknown_since IS NOT NULL
            WHEN 'PAYMENT_SLOW_QUERY' THEN next_attempt_at IS NULL AND next_query_at IS NOT NULL AND unknown_since IS NOT NULL
            WHEN 'BACKGROUND_QUERY' THEN next_attempt_at IS NULL AND next_query_at IS NOT NULL
            ELSE retry_phase IS NULL AND next_attempt_at IS NULL AND next_query_at IS NULL
        END)),
    ADD CONSTRAINT saga_steps_retry_payment_queries
        CHECK (retry_revision IS NULL OR
            ((operation IN ('CAPTURE','REFUND') AND query_count = fast_query_count + slow_query_count)
            OR (operation NOT IN ('CAPTURE','REFUND') AND fast_query_count = 0
                AND slow_query_count = 0 AND payment_lookup_count = 0)));

ALTER TABLE saga_attempts
    ADD COLUMN slot_revision bigint CHECK (slot_revision > 0),
    ADD COLUMN slot_due_at timestamptz,
    ADD COLUMN slot_generation bigint CHECK (slot_generation >= 0),
    ADD COLUMN slot_phase varchar(32),
    ADD COLUMN slot_reason varchar(40),
    ADD COLUMN retry_evidence_id uuid REFERENCES verified_evidence(evidence_id),
    ADD CONSTRAINT saga_attempts_retry_slot_metadata CHECK (
        (slot_revision IS NULL AND slot_due_at IS NULL AND slot_generation IS NULL
            AND slot_phase IS NULL AND slot_reason IS NULL)
        OR (slot_revision IS NOT NULL AND slot_due_at IS NOT NULL AND slot_generation IS NOT NULL
            AND slot_phase IS NOT NULL AND slot_reason IS NOT NULL)),
    ADD CONSTRAINT saga_attempts_unique_retry_slot UNIQUE (step_id, slot_revision);
