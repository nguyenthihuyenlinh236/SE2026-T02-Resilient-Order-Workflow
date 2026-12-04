-- Existing client/customer identifiers are retained for legacy reconciliation only.
-- Registering an account with the same identifier must not acquire an old Order.
DROP TRIGGER orders_map_legacy_owner ON orders;
DROP FUNCTION map_legacy_order_owner();

ALTER TABLE orders ALTER COLUMN owner_principal_id DROP NOT NULL;
ALTER TABLE payment_obligations ALTER COLUMN owner_principal_id DROP NOT NULL;

UPDATE payment_obligations p
SET owner_principal_id = NULL
FROM orders o
WHERE p.order_id = o.order_id AND o.consent_status = 'LEGACY_UNVERIFIED';

UPDATE orders SET owner_principal_id = NULL WHERE consent_status = 'LEGACY_UNVERIFIED';

ALTER TABLE orders ADD CONSTRAINT orders_verified_consent_requires_owner
    CHECK (consent_status <> 'VERIFIED' OR owner_principal_id IS NOT NULL);

-- Old idempotency records are retained with their original scope and hash for
-- migration/reconciliation. Authenticated replay must use this separate namespace.
ALTER TABLE orders ADD CONSTRAINT orders_order_owner_unique UNIQUE (order_id, owner_principal_id);
ALTER TABLE payment_obligations
    ADD CONSTRAINT payment_obligations_order_owner_fk
        FOREIGN KEY (order_id, owner_principal_id) REFERENCES orders(order_id, owner_principal_id);

CREATE TABLE order_idempotency (
    owner_principal_id VARCHAR(128) NOT NULL REFERENCES users(principal_id),
    idempotency_key VARCHAR(512) NOT NULL,
    payload_hash CHAR(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version VARCHAR(64) NOT NULL,
    order_id VARCHAR(128),
    response_payload JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    completed_at TIMESTAMPTZ,
    PRIMARY KEY (owner_principal_id, idempotency_key),
    FOREIGN KEY (order_id, owner_principal_id) REFERENCES orders(order_id, owner_principal_id),
    CHECK ((order_id IS NULL AND response_payload IS NULL AND completed_at IS NULL)
        OR (order_id IS NOT NULL AND response_payload IS NOT NULL AND completed_at IS NOT NULL))
);

ALTER TABLE order_items ADD COLUMN currency VARCHAR(3);
UPDATE order_items i SET currency = o.currency FROM orders o WHERE i.order_id = o.order_id;

-- The existing writer does not send line currency. The immutable Order pricing
-- snapshot is the source here, including historical rows; never read current catalog.
CREATE FUNCTION set_order_item_snapshot_currency() RETURNS trigger AS $$
BEGIN
    IF NEW.currency IS NULL THEN
        SELECT currency INTO NEW.currency FROM orders WHERE order_id = NEW.order_id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER order_items_snapshot_currency
BEFORE INSERT ON order_items FOR EACH ROW EXECUTE FUNCTION set_order_item_snapshot_currency();
ALTER TABLE orders ADD CONSTRAINT orders_order_currency_unique UNIQUE (order_id, currency);
ALTER TABLE order_items
    ALTER COLUMN currency SET NOT NULL,
    ADD CONSTRAINT order_items_order_currency_fk
        FOREIGN KEY (order_id, currency) REFERENCES orders(order_id, currency);

-- Preserve the legacy claim on Order as an observation only. Do not grant a Saga
-- lease from an old claim or open forward dispatch for rows without reviewed authority.
ALTER TABLE sagas ALTER COLUMN forward_dispatch_open SET DEFAULT FALSE;
UPDATE sagas s
SET forward_dispatch_open = FALSE,
    claim_token = NULL, claimed_at = NULL, lease_until = NULL,
    branch = CASE
        WHEN o.status IN ('FAILED','COMPENSATING','COMPENSATION_FAILED') THEN 'FAILURE'
        WHEN o.status IN ('EXPIRED','EXPIRING') THEN 'EXPIRY'
        ELSE s.branch END
FROM orders o
WHERE o.order_id = s.order_id AND o.consent_status = 'LEGACY_UNVERIFIED';

ALTER TABLE saga_intents
    DROP CONSTRAINT saga_intents_status_valid,
    DROP CONSTRAINT saga_intents_dispatch_valid,
    ALTER COLUMN status SET DEFAULT 'LEGACY_UNVERIFIED',
    ADD CONSTRAINT saga_intents_status_valid CHECK
        (status IN ('LEGACY_UNVERIFIED','AUTHORIZED','DISPATCH_AUTHORIZED','CLOSED')),
    ADD CONSTRAINT saga_intents_dispatch_valid CHECK (
        (status IN ('LEGACY_UNVERIFIED','AUTHORIZED') AND dispatch_authorized_at IS NULL AND closed_at IS NULL)
        OR (status = 'DISPATCH_AUTHORIZED' AND dispatch_authorized_at IS NOT NULL AND closed_at IS NULL)
        OR (status = 'CLOSED' AND closed_at IS NOT NULL));

-- Legacy step progress cannot prove a Gate dispatch or canonical closure. Keep
-- counts, timestamps and outcomes on the original step for reconciliation.
UPDATE saga_intents
SET dispatch_authorized_at = NULL, closed_at = NULL, status = 'LEGACY_UNVERIFIED'
WHERE hash_schema_version = 'legacy-pre-v006';

-- Reuse the V006 adapter and its legacy ON CONFLICT path. The INSERT is normalized
-- even if the old adapter explicitly supplies AUTHORIZED.
CREATE FUNCTION quarantine_legacy_saga_intent() RETURNS trigger AS $$
BEGIN
    IF NEW.hash_schema_version = 'legacy-pre-v006' AND NEW.status = 'AUTHORIZED' THEN
        NEW.status := 'LEGACY_UNVERIFIED';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER saga_intents_quarantine_legacy
BEFORE INSERT ON saga_intents FOR EACH ROW EXECUTE FUNCTION quarantine_legacy_saga_intent();

ALTER TABLE payment_obligations
    DROP CONSTRAINT order_payment_current_attempt_fk,
    DROP CONSTRAINT order_payment_successful_attempt_fk,
    ADD CONSTRAINT order_payment_current_attempt_fk
        FOREIGN KEY (obligation_id, current_attempt_id)
        REFERENCES payment_attempts(obligation_id, attempt_id) DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT order_payment_successful_attempt_fk
        FOREIGN KEY (obligation_id, successful_attempt_id)
        REFERENCES payment_attempts(obligation_id, attempt_id) DEFERRABLE INITIALLY DEFERRED;

-- Where the legacy step supplies the command identity, keep a queryable Attempt.
-- Reconciliation must obtain authoritative evidence before assigning a successful
-- pointer. An outcome with no command row remains only on the Order projection.
INSERT INTO payment_attempts(attempt_id, obligation_id, ordinal, command_id, intent_id,
    idempotency_key, payload_hash, hash_schema_version, payment_id, status, amount,
    currency, created_at, updated_at)
SELECT gen_random_uuid(), p.obligation_id, 1, st.command_id, st.intent_id,
    st.idempotency_key, st.payload_hash, st.hash_schema_version, o.payment_id,
    CASE WHEN st.status = 'NOT_STARTED' AND st.attempt_count = 0
                  AND o.capture_status = 'NOT_STARTED' AND o.payment_id IS NULL
         THEN 'NOT_STARTED' ELSE 'UNKNOWN' END,
    o.total_amount, o.currency, st.created_at, st.updated_at
FROM saga_steps st
JOIN sagas s ON s.saga_id = st.saga_id
JOIN orders o ON o.order_id = s.order_id
JOIN payment_obligations p ON p.order_id = o.order_id
WHERE st.operation = 'CAPTURE' AND st.hash_schema_version = 'legacy-pre-v006'
  AND NOT EXISTS (SELECT 1 FROM payment_attempts a WHERE a.obligation_id = p.obligation_id);

UPDATE payment_obligations p
SET current_attempt_id = a.attempt_id
FROM payment_attempts a
WHERE a.obligation_id = p.obligation_id AND a.ordinal = 1
  AND a.hash_schema_version = 'legacy-pre-v006' AND p.current_attempt_id IS NULL;

UPDATE saga_intents i
SET payment_attempt_id = a.attempt_id
FROM payment_attempts a
WHERE a.intent_id = i.intent_id AND a.hash_schema_version = 'legacy-pre-v006'
  AND i.payment_attempt_id IS NULL;

ALTER TABLE orders
    DROP CONSTRAINT orders_reservation_status_valid,
    DROP CONSTRAINT orders_unknown_operation_valid,
    ADD CONSTRAINT orders_reservation_status_valid CHECK
        (reservation_status IN ('NOT_CREATED','RESERVED','COMMITTED','RELEASED','REJECTED','UNKNOWN')),
    ADD CONSTRAINT orders_unknown_operation_valid CHECK
        ((reservation_status = 'UNKNOWN' AND (unknown_operation IS NULL
            OR unknown_operation IN ('RESERVE','COMMIT','RELEASE','CANCEL','UNDO_COMMIT','CLOSURE')))
          OR (reservation_status <> 'UNKNOWN' AND unknown_operation IS NULL));

ALTER TABLE saga_steps
    DROP CONSTRAINT saga_steps_operation_valid,
    DROP CONSTRAINT saga_steps_query_count_valid,
    ADD CONSTRAINT saga_steps_query_count_valid CHECK
        (query_count >= 0 AND (operation NOT IN ('CAPTURE','REFUND') OR query_count <= 30)),
    ADD CONSTRAINT saga_steps_operation_valid CHECK
        (operation IN ('RESERVE','CAPTURE','COMMIT','RELEASE','CANCEL','UNDO_COMMIT','REFUND','CLOSURE'));

ALTER TABLE gate_invocations DROP CONSTRAINT gate_invocations_decision_valid;
UPDATE gate_invocations SET decision = 'DENIED' WHERE decision = 'REJECTED';
ALTER TABLE gate_invocations
    ADD COLUMN claim_token_hash CHAR(64) CHECK (claim_token_hash ~ '^[0-9a-f]{64}$'),
    ADD COLUMN reason_code VARCHAR(64),
    ADD CONSTRAINT gate_invocations_decision_valid CHECK (decision IN ('ACCEPTED','DENIED')),
    ADD CONSTRAINT gate_invocations_accepted_requires_claim
        CHECK (decision <> 'ACCEPTED' OR claim_token_hash IS NOT NULL) NOT VALID;

ALTER TABLE verified_evidence
    ADD COLUMN command_id UUID,
    ADD COLUMN resource_id VARCHAR(128),
    ADD COLUMN command_payload_hash CHAR(64) CHECK (command_payload_hash ~ '^[0-9a-f]{64}$'),
    ADD COLUMN evidence_hash CHAR(64) CHECK (evidence_hash ~ '^[0-9a-f]{64}$'),
    ADD COLUMN reason_code VARCHAR(64),
    ADD COLUMN amount NUMERIC(19,2) CHECK (amount > 0),
    ADD COLUMN currency VARCHAR(3) CHECK (currency ~ '^[A-Z]{3}$'),
    ADD COLUMN received_at TIMESTAMPTZ,
    ADD CONSTRAINT verified_evidence_canonical_identity CHECK
        (intent_id IS NOT NULL AND command_id IS NOT NULL AND command_payload_hash IS NOT NULL
         AND evidence_hash IS NOT NULL AND received_at IS NOT NULL
         AND (amount IS NULL) = (currency IS NULL)) NOT VALID;

ALTER TABLE saga_audit ADD COLUMN evidence_ids UUID[] NOT NULL DEFAULT ARRAY[]::UUID[];

ALTER TABLE payment_attempts ADD COLUMN debit_evidence VARCHAR(16)
    CHECK ((debit_evidence IS NULL)
        OR (debit_evidence = 'POSTED' AND status = 'SUCCEEDED')
        OR (debit_evidence = 'NO_DEBIT' AND status = 'FAILED'));

-- Historical Outbox rows retain payload/hash/publish state. Canonical events
-- must supply all four routing/envelope fields and a valid publish schedule.
ALTER TABLE outbox_events ADD CONSTRAINT outbox_canonical_fields_together CHECK (
    (aggregate_version IS NULL AND envelope IS NULL AND exchange_name IS NULL AND routing_key IS NULL
        AND claim_token IS NULL)
    OR (aggregate_version IS NOT NULL AND envelope IS NOT NULL
        AND jsonb_typeof(envelope) = 'object' AND exchange_name IS NOT NULL AND routing_key IS NOT NULL
        AND (publish_status <> 'NEW' OR next_attempt_at IS NOT NULL))
) NOT VALID;
