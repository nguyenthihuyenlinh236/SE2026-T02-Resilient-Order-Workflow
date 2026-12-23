-- Stop delivery workers before upgrading the queue and its readers together.
ALTER TABLE payment_evidence_delivery
    ADD COLUMN delivery_id UUID,
    ADD COLUMN closure_original_intent_id UUID,
    ADD COLUMN closure_resource_version NUMERIC;

UPDATE payment_evidence_delivery SET delivery_id = journal_id;

ALTER TABLE payment_evidence_delivery
    DROP CONSTRAINT payment_evidence_delivery_pkey;
ALTER TABLE payment_evidence_delivery
    ALTER COLUMN journal_id DROP NOT NULL,
    ADD PRIMARY KEY (delivery_id),
    ADD UNIQUE (journal_id),
    ADD UNIQUE (closure_original_intent_id, closure_resource_version),
    ADD FOREIGN KEY (closure_original_intent_id, closure_resource_version)
        REFERENCES payment_closure_proof_history(intent_id, resource_version) MATCH FULL ON DELETE RESTRICT,
    ADD CONSTRAINT payment_delivery_exact_proof CHECK (
        (journal_id IS NOT NULL AND journal_id = delivery_id AND closure_original_intent_id IS NULL
            AND closure_resource_version IS NULL)
        OR (journal_id IS NULL AND closure_original_intent_id IS NOT NULL AND closure_resource_version IS NOT NULL)
    );

CREATE OR REPLACE FUNCTION reject_payment_evidence_delivery_identity_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF ROW(NEW.delivery_id, NEW.journal_id, NEW.closure_original_intent_id, NEW.closure_resource_version,
           NEW.correlation_id, NEW.created_at) IS DISTINCT FROM
       ROW(OLD.delivery_id, OLD.journal_id, OLD.closure_original_intent_id, OLD.closure_resource_version,
           OLD.correlation_id, OLD.created_at) THEN
        RAISE EXCEPTION 'Payment evidence delivery identity is immutable' USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;

DROP INDEX payment_evidence_delivery_due_idx;
DROP INDEX payment_evidence_delivery_expiry_idx;
CREATE INDEX payment_evidence_delivery_due_idx
    ON payment_evidence_delivery(next_attempt_at, delivery_id) WHERE state = 'PENDING';
CREATE INDEX payment_evidence_delivery_expiry_idx
    ON payment_evidence_delivery(lease_until, delivery_id) WHERE state = 'IN_FLIGHT';
