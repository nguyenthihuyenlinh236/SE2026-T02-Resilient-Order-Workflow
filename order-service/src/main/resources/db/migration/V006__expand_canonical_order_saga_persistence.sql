-- D1.1 expand migration. V001-V005 remain immutable. Data is backfilled only when
-- the legacy schema contains a verifiable source; no remote evidence is invented.

CREATE TABLE users (
    principal_id VARCHAR(128) PRIMARY KEY,
    username VARCHAR(128) UNIQUE,
    password_hash VARCHAR(255),
    display_name VARCHAR(255),
    roles TEXT[] NOT NULL DEFAULT ARRAY[]::TEXT[],
    status VARCHAR(32) NOT NULL DEFAULT 'LEGACY_PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT users_principal_format CHECK (principal_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    CONSTRAINT users_status_valid CHECK (status IN ('LEGACY_PENDING','ACTIVE','DISABLED')),
    CONSTRAINT users_credentials_valid CHECK
        ((status = 'LEGACY_PENDING' AND username IS NULL AND password_hash IS NULL)
         OR (status IN ('ACTIVE','DISABLED') AND username IS NOT NULL AND password_hash IS NOT NULL)),
    CONSTRAINT users_timestamps_ordered CHECK (updated_at >= created_at)
);

INSERT INTO users(principal_id, status, created_at, updated_at)
SELECT customer_id, 'LEGACY_PENDING', min(created_at), max(updated_at)
FROM orders
GROUP BY customer_id;

ALTER TABLE orders
    ADD COLUMN owner_principal_id VARCHAR(128),
    ADD COLUMN payment_method VARCHAR(32),
    ADD COLUMN payment_consent_at TIMESTAMPTZ,
    ADD COLUMN payment_consent_reference VARCHAR(128),
    ADD COLUMN consent_status VARCHAR(32) NOT NULL DEFAULT 'LEGACY_UNVERIFIED';

UPDATE orders SET owner_principal_id = customer_id;

ALTER TABLE orders
    ALTER COLUMN owner_principal_id SET NOT NULL,
    ADD CONSTRAINT orders_owner_principal_fk FOREIGN KEY (owner_principal_id) REFERENCES users(principal_id),
    ADD CONSTRAINT orders_payment_method_valid CHECK
        (payment_method IS NULL OR payment_method IN ('MOCK_ACCOUNT')),
    ADD CONSTRAINT orders_consent_status_valid CHECK
        (consent_status IN ('LEGACY_UNVERIFIED','VERIFIED')),
    ADD CONSTRAINT orders_consent_snapshot_valid CHECK
        ((consent_status = 'LEGACY_UNVERIFIED' AND payment_method IS NULL
            AND payment_consent_at IS NULL AND payment_consent_reference IS NULL)
         OR (consent_status = 'VERIFIED' AND payment_method IS NOT NULL
            AND payment_consent_at IS NOT NULL AND payment_consent_reference IS NOT NULL));

-- Expand-phase adapter for the legacy Create Order writer. It preserves the existing
-- principal snapshot but does not mark credentials or consent as verified. O01/O02
-- will replace this input path with authenticated principal and consent data.
CREATE FUNCTION map_legacy_order_owner() RETURNS trigger AS $$
BEGIN
    IF NEW.owner_principal_id IS NULL THEN
        NEW.owner_principal_id := NEW.customer_id;
    END IF;
    INSERT INTO users(principal_id, status, created_at, updated_at)
    VALUES (NEW.owner_principal_id, 'LEGACY_PENDING', NEW.created_at, NEW.updated_at)
    ON CONFLICT (principal_id) DO NOTHING;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER orders_map_legacy_owner
BEFORE INSERT ON orders
FOR EACH ROW EXECUTE FUNCTION map_legacy_order_owner();

ALTER TABLE idempotency_records
    ADD COLUMN hash_schema_version VARCHAR(64) NOT NULL DEFAULT 'legacy-pre-v006';

ALTER TABLE sagas
    DROP CONSTRAINT sagas_branch_valid,
    DROP CONSTRAINT sagas_operation_valid,
    ADD COLUMN claim_token UUID,
    ADD COLUMN claimed_at TIMESTAMPTZ,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN forward_dispatch_open BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN next_action_at TIMESTAMPTZ,
    ADD COLUMN compensation_reason VARCHAR(128),
    ADD COLUMN manual_intervention_required BOOLEAN NOT NULL DEFAULT FALSE;

-- Transfer the only verifiable legacy claim into Saga. The Order columns remain an
-- observation projection until D1.2 rewires all writers; they never grant authority.
UPDATE sagas s
SET claim_token = o.claim_token,
    claimed_at = o.claimed_at,
    lease_until = o.lease_until,
    generation = CASE WHEN o.claim_token IS NULL THEN 0 ELSE 1 END
FROM orders o
WHERE o.order_id = s.order_id;

UPDATE sagas
SET branch = CASE branch
    WHEN 'FORWARD' THEN 'SUCCESS'
    WHEN 'EXPIRATION' THEN 'EXPIRY'
    ELSE branch
END;

ALTER TABLE sagas
    ALTER COLUMN branch SET DEFAULT 'SUCCESS',
    ADD CONSTRAINT sagas_branch_valid CHECK (branch IN ('SUCCESS','FAILURE','EXPIRY','LATE_REFUND')),
    ADD CONSTRAINT sagas_operation_valid CHECK
        (current_operation IS NULL OR current_operation IN
            ('RESERVE','CAPTURE','COMMIT','RELEASE','CANCEL','UNDO_COMMIT','REFUND','CLOSURE')),
    ADD CONSTRAINT sagas_claim_fields_together CHECK
        ((claim_token IS NULL AND claimed_at IS NULL AND lease_until IS NULL)
         OR (claim_token IS NOT NULL AND claimed_at IS NOT NULL AND lease_until > claimed_at)),
    ADD CONSTRAINT sagas_generation_nonnegative CHECK (generation >= 0),
    ADD CONSTRAINT sagas_claim_generation_valid CHECK (claim_token IS NULL OR generation > 0);

-- Transitional input adapter: storage is always canonical even while D1.2 replaces
-- legacy SQL literals. It does not introduce another authority source.
CREATE FUNCTION normalize_legacy_saga_branch() RETURNS trigger AS $$
BEGIN
    IF NEW.branch = 'FORWARD' THEN NEW.branch := 'SUCCESS'; END IF;
    IF NEW.branch = 'EXPIRATION' THEN NEW.branch := 'EXPIRY'; END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER sagas_normalize_legacy_branch
BEFORE INSERT OR UPDATE OF branch ON sagas
FOR EACH ROW EXECUTE FUNCTION normalize_legacy_saga_branch();

CREATE TABLE payment_obligations (
    obligation_id UUID PRIMARY KEY,
    order_id VARCHAR(128) NOT NULL UNIQUE REFERENCES orders(order_id),
    owner_principal_id VARCHAR(128) NOT NULL REFERENCES users(principal_id),
    status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
    current_attempt_id UUID,
    successful_attempt_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    closed_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT order_payment_obligation_status_valid CHECK (status IN ('OPEN','SATISFIED','CLOSED')),
    CONSTRAINT order_payment_obligation_version_nonnegative CHECK (version >= 0),
    CONSTRAINT order_payment_obligation_closed_valid CHECK
        ((status = 'CLOSED' AND closed_at IS NOT NULL) OR (status <> 'CLOSED' AND closed_at IS NULL))
);

INSERT INTO payment_obligations(obligation_id, order_id, owner_principal_id, created_at, updated_at)
SELECT gen_random_uuid(), order_id, owner_principal_id, created_at, updated_at
FROM orders;

CREATE FUNCTION create_order_payment_obligation() RETURNS trigger AS $$
BEGIN
    INSERT INTO payment_obligations(
        obligation_id, order_id, owner_principal_id, created_at, updated_at)
    VALUES (gen_random_uuid(), NEW.order_id, NEW.owner_principal_id, NEW.created_at, NEW.updated_at);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER orders_create_payment_obligation
AFTER INSERT ON orders
FOR EACH ROW EXECUTE FUNCTION create_order_payment_obligation();

CREATE TABLE payment_attempts (
    attempt_id UUID PRIMARY KEY,
    obligation_id UUID NOT NULL REFERENCES payment_obligations(obligation_id),
    ordinal INTEGER NOT NULL,
    command_id UUID NOT NULL,
    intent_id UUID,
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    payload_hash CHAR(64) NOT NULL,
    hash_schema_version VARCHAR(64) NOT NULL,
    payment_id VARCHAR(128) UNIQUE,
    status VARCHAR(32) NOT NULL DEFAULT 'NOT_STARTED',
    reason_code VARCHAR(64),
    retryable BOOLEAN NOT NULL DEFAULT FALSE,
    amount NUMERIC(19,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    final_at TIMESTAMPTZ,
    CONSTRAINT order_payment_attempt_ordinal_positive CHECK (ordinal > 0),
    CONSTRAINT order_payment_attempt_hash_valid CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT order_payment_attempt_status_valid CHECK
        (status IN ('NOT_STARTED','IN_PROGRESS','SUCCEEDED','FAILED','UNKNOWN')),
    CONSTRAINT order_payment_attempt_amount_positive CHECK (amount > 0),
    CONSTRAINT order_payment_attempt_currency_valid CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT order_payment_attempt_final_valid CHECK
        ((status IN ('SUCCEEDED','FAILED') AND final_at IS NOT NULL)
         OR (status NOT IN ('SUCCEEDED','FAILED') AND final_at IS NULL)),
    UNIQUE (obligation_id, ordinal),
    UNIQUE (obligation_id, attempt_id)
);

ALTER TABLE payment_obligations
    ADD CONSTRAINT order_payment_current_attempt_fk
        FOREIGN KEY (current_attempt_id) REFERENCES payment_attempts(attempt_id) DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT order_payment_successful_attempt_fk
        FOREIGN KEY (successful_attempt_id) REFERENCES payment_attempts(attempt_id) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE saga_intents (
    intent_id UUID PRIMARY KEY,
    saga_id UUID NOT NULL REFERENCES sagas(saga_id),
    operation VARCHAR(16) NOT NULL,
    command_id UUID NOT NULL,
    payment_attempt_id UUID REFERENCES payment_attempts(attempt_id),
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    request_payload JSONB NOT NULL,
    saga_payload JSONB NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    hash_schema_version VARCHAR(64) NOT NULL,
    issued_generation BIGINT NOT NULL,
    dispatch_authorized_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    status VARCHAR(32) NOT NULL DEFAULT 'AUTHORIZED',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT saga_intents_operation_valid CHECK (operation IN
        ('RESERVE','CAPTURE','COMMIT','RELEASE','CANCEL','UNDO_COMMIT','REFUND','CLOSURE')),
    CONSTRAINT saga_intents_hash_valid CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT saga_intents_generation_nonnegative CHECK (issued_generation >= 0),
    CONSTRAINT saga_intents_status_valid CHECK
        (status IN ('AUTHORIZED','DISPATCH_AUTHORIZED','CLOSED')),
    CONSTRAINT saga_intents_dispatch_valid CHECK
        ((status = 'AUTHORIZED' AND dispatch_authorized_at IS NULL AND closed_at IS NULL)
         OR (status = 'DISPATCH_AUTHORIZED' AND dispatch_authorized_at IS NOT NULL AND closed_at IS NULL)
         OR (status = 'CLOSED' AND closed_at IS NOT NULL)),
    UNIQUE (saga_id, operation, command_id)
);

INSERT INTO saga_intents(intent_id, saga_id, operation, command_id, idempotency_key,
                         request_payload, saga_payload, payload_hash, hash_schema_version,
                         issued_generation, dispatch_authorized_at, closed_at, status,
                         created_at, updated_at)
SELECT gen_random_uuid(), st.saga_id, st.operation, st.command_id, st.idempotency_key,
       st.request_payload, st.saga_payload, st.payload_hash, 'legacy-pre-v006',
       s.generation,
       CASE WHEN st.attempt_count > 0 THEN st.updated_at ELSE NULL END,
       CASE WHEN st.status IN ('SUCCEEDED','FAILED') THEN st.completed_at ELSE NULL END,
       CASE WHEN st.status IN ('SUCCEEDED','FAILED') THEN 'CLOSED'
            WHEN st.attempt_count > 0 THEN 'DISPATCH_AUTHORIZED'
            ELSE 'AUTHORIZED' END,
       st.created_at, st.updated_at
FROM saga_steps st
JOIN sagas s ON s.saga_id = st.saga_id;

ALTER TABLE saga_steps
    ADD COLUMN intent_id UUID,
    ADD COLUMN hash_schema_version VARCHAR(64) NOT NULL DEFAULT 'legacy-pre-v006',
    ADD COLUMN policy_version VARCHAR(64) NOT NULL DEFAULT 'legacy-pre-v006',
    ADD COLUMN saga_generation BIGINT;

UPDATE saga_steps st
SET intent_id = i.intent_id,
    saga_generation = i.issued_generation
FROM saga_intents i
WHERE i.saga_id = st.saga_id AND i.operation = st.operation AND i.command_id = st.command_id;

-- Expand-phase adapter for legacy step writers. The row is stored through a real
-- canonical intent; no evidence or dispatch success is inferred.
CREATE FUNCTION materialize_legacy_step_intent() RETURNS trigger AS $$
DECLARE
    canonical_intent_id UUID;
    current_generation BIGINT;
BEGIN
    IF NEW.intent_id IS NOT NULL THEN
        RETURN NEW;
    END IF;
    -- Preserve the legacy ON CONFLICT(saga_id,operation) replay path during the
    -- expand phase without creating an orphan/duplicate intent in BEFORE INSERT.
    SELECT st.intent_id, st.saga_generation
    INTO canonical_intent_id, current_generation
    FROM saga_steps st
    WHERE st.saga_id = NEW.saga_id AND st.operation = NEW.operation;
    IF canonical_intent_id IS NOT NULL THEN
        NEW.intent_id := canonical_intent_id;
        NEW.saga_generation := current_generation;
        RETURN NEW;
    END IF;
    canonical_intent_id := gen_random_uuid();
    SELECT generation INTO current_generation FROM sagas WHERE saga_id = NEW.saga_id;
    INSERT INTO saga_intents(intent_id, saga_id, operation, command_id, idempotency_key,
                             request_payload, saga_payload, payload_hash, hash_schema_version,
                             issued_generation, status, created_at, updated_at)
    VALUES (canonical_intent_id, NEW.saga_id, NEW.operation, NEW.command_id, NEW.idempotency_key,
            NEW.request_payload, NEW.saga_payload, NEW.payload_hash, 'legacy-pre-v006',
            current_generation, 'AUTHORIZED', NEW.created_at, NEW.updated_at);
    NEW.intent_id := canonical_intent_id;
    NEW.saga_generation := current_generation;
    NEW.hash_schema_version := 'legacy-pre-v006';
    NEW.policy_version := 'legacy-pre-v006';
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER saga_steps_materialize_legacy_intent
BEFORE INSERT ON saga_steps
FOR EACH ROW EXECUTE FUNCTION materialize_legacy_step_intent();

ALTER TABLE saga_steps
    ALTER COLUMN intent_id SET NOT NULL,
    ADD CONSTRAINT saga_steps_intent_fk FOREIGN KEY (intent_id) REFERENCES saga_intents(intent_id),
    ADD CONSTRAINT saga_steps_intent_unique UNIQUE (intent_id),
    ADD CONSTRAINT saga_steps_generation_nonnegative CHECK (saga_generation IS NULL OR saga_generation >= 0);

ALTER TABLE payment_attempts
    ADD CONSTRAINT order_payment_attempt_intent_fk FOREIGN KEY (intent_id) REFERENCES saga_intents(intent_id);

CREATE TABLE gate_invocations (
    invocation_id UUID PRIMARY KEY,
    intent_id UUID NOT NULL REFERENCES saga_intents(intent_id),
    target_transaction_id VARCHAR(128) NOT NULL,
    generation BIGINT NOT NULL,
    decision VARCHAR(16) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ,
    CONSTRAINT gate_invocations_generation_nonnegative CHECK (generation >= 0),
    CONSTRAINT gate_invocations_decision_valid CHECK (decision IN ('ACCEPTED','REJECTED')),
    CONSTRAINT gate_invocations_hash_valid CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    UNIQUE (intent_id, target_transaction_id)
);

CREATE TABLE verified_evidence (
    evidence_id UUID PRIMARY KEY,
    order_id VARCHAR(128) NOT NULL REFERENCES orders(order_id),
    source_service VARCHAR(64) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    entity_id VARCHAR(128) NOT NULL,
    evidence_version VARCHAR(64) NOT NULL,
    intent_id UUID REFERENCES saga_intents(intent_id),
    payment_attempt_id UUID REFERENCES payment_attempts(attempt_id),
    status VARCHAR(32) NOT NULL,
    payload JSONB NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    hash_schema_version VARCHAR(64) NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    verified_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT verified_evidence_operation_valid CHECK (operation IN
        ('RESERVE','CAPTURE','COMMIT','RELEASE','CANCEL','UNDO_COMMIT','REFUND','CLOSURE')),
    CONSTRAINT verified_evidence_hash_valid CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    UNIQUE (source_service, operation, entity_id, evidence_version)
);

CREATE TABLE saga_obligations (
    obligation_id UUID PRIMARY KEY,
    saga_id UUID NOT NULL REFERENCES sagas(saga_id),
    order_id VARCHAR(128) NOT NULL REFERENCES orders(order_id),
    type VARCHAR(32) NOT NULL,
    owner_service VARCHAR(64) NOT NULL,
    related_entity_id VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    opened_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    closed_at TIMESTAMPTZ,
    CONSTRAINT saga_obligations_status_valid CHECK (status IN ('OPEN','CLOSED')),
    CONSTRAINT saga_obligations_closed_valid CHECK
        ((status = 'CLOSED' AND closed_at IS NOT NULL) OR (status = 'OPEN' AND closed_at IS NULL)),
    UNIQUE (order_id, type, related_entity_id)
);

CREATE TABLE saga_audit (
    audit_id UUID PRIMARY KEY,
    saga_id UUID NOT NULL REFERENCES sagas(saga_id),
    order_id VARCHAR(128) NOT NULL REFERENCES orders(order_id),
    actor_type VARCHAR(32) NOT NULL,
    actor_id VARCHAR(128),
    action VARCHAR(64) NOT NULL,
    old_state JSONB,
    new_state JSONB,
    reason_code VARCHAR(128),
    correlation_id VARCHAR(128) NOT NULL,
    happened_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT saga_audit_actor_valid CHECK (actor_type IN ('SYSTEM','WORKER','OPERATOR')),
    CONSTRAINT saga_audit_correlation_not_blank CHECK (length(btrim(correlation_id)) > 0)
);

ALTER TABLE outbox_events
    ADD COLUMN order_id VARCHAR(128) REFERENCES orders(order_id),
    ADD COLUMN aggregate_version BIGINT,
    ADD COLUMN envelope JSONB,
    ADD COLUMN exchange_name VARCHAR(128),
    ADD COLUMN routing_key VARCHAR(128),
    ADD COLUMN claim_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN created_at TIMESTAMPTZ;

UPDATE outbox_events
SET order_id = aggregate_id,
    created_at = occurred_at;

ALTER TABLE outbox_events
    ALTER COLUMN order_id SET NOT NULL,
    ALTER COLUMN created_at SET NOT NULL,
    ADD CONSTRAINT outbox_order_aggregate_match CHECK (order_id = aggregate_id),
    ADD CONSTRAINT outbox_aggregate_version_positive CHECK
        (aggregate_version IS NULL OR aggregate_version > 0),
    ADD CONSTRAINT outbox_publish_claim_valid CHECK
        ((claim_token IS NULL AND lease_until IS NULL)
         OR (claim_token IS NOT NULL AND lease_until IS NOT NULL));

-- Expand-phase adapter for the existing terminal writer. It copies only fields
-- already present in the same immutable event; unverifiable canonical metadata
-- such as aggregate_version/envelope/routing remains NULL.
CREATE FUNCTION map_legacy_outbox_fields() RETURNS trigger AS $$
BEGIN
    IF NEW.order_id IS NULL THEN NEW.order_id := NEW.aggregate_id; END IF;
    IF NEW.created_at IS NULL THEN NEW.created_at := NEW.occurred_at; END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER outbox_map_legacy_fields
BEFORE INSERT ON outbox_events
FOR EACH ROW EXECUTE FUNCTION map_legacy_outbox_fields();

CREATE UNIQUE INDEX outbox_canonical_terminal_unique
    ON outbox_events(order_id, aggregate_version, event_type)
    WHERE aggregate_version IS NOT NULL;

CREATE INDEX sagas_canonical_expired_lease_idx
    ON sagas(lease_until, order_id)
    WHERE claim_token IS NOT NULL AND status <> 'COMPLETED';
CREATE INDEX orders_terminal_retention_idx
    ON orders(terminal_at) WHERE terminal_at IS NOT NULL;
CREATE INDEX saga_intents_due_dispatch_idx
    ON saga_intents(status, updated_at) WHERE status <> 'CLOSED';
CREATE INDEX verified_evidence_order_idx
    ON verified_evidence(order_id, operation, verified_at);
CREATE INDEX saga_obligations_open_idx
    ON saga_obligations(order_id, type) WHERE status = 'OPEN';

COMMENT ON COLUMN orders.claim_token IS
    'Legacy observation projection only. sagas.claim_token is the sole authority.';
COMMENT ON COLUMN orders.claimed_at IS
    'Legacy observation projection only. sagas.claimed_at is the sole authority.';
COMMENT ON COLUMN orders.lease_until IS
    'Legacy observation projection only. sagas.lease_until is the sole authority.';
COMMENT ON COLUMN outbox_events.aggregate_version IS
    'NULL only for unverifiable legacy events; canonical terminal writers must supply it.';
