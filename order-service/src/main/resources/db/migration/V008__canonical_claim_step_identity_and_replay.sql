ALTER TABLE order_idempotency ADD COLUMN response_code INTEGER;
UPDATE order_idempotency SET response_code = 202 WHERE completed_at IS NOT NULL;
ALTER TABLE order_idempotency
    DROP CONSTRAINT order_idempotency_check,
    ADD CONSTRAINT order_idempotency_snapshot_valid CHECK (
        (order_id IS NULL AND response_code IS NULL AND response_payload IS NULL AND completed_at IS NULL)
        OR (response_code IS NOT NULL AND response_payload IS NOT NULL AND completed_at IS NOT NULL AND (
            (response_code = 202 AND order_id IS NOT NULL)
            OR (response_code BETWEEN 400 AND 499 AND response_code NOT IN (408, 425, 429)
                AND order_id IS NULL)
        ))
    );

-- A completed replay is immutable, including a rejection without an Order.
CREATE FUNCTION preserve_completed_order_replay() RETURNS trigger AS $$
BEGIN
    IF OLD.completed_at IS NOT NULL AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'Completed Order replay is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER order_idempotency_preserve_completed
BEFORE UPDATE ON order_idempotency FOR EACH ROW EXECUTE FUNCTION preserve_completed_order_replay();

-- Old writers can materialize history, but cannot mint canonical authority.
CREATE OR REPLACE FUNCTION materialize_legacy_step_intent() RETURNS trigger AS $$
BEGIN
    IF NEW.intent_id IS NOT NULL THEN RETURN NEW; END IF;
    NEW.intent_id := gen_random_uuid();
    SELECT generation INTO NEW.saga_generation FROM sagas WHERE saga_id = NEW.saga_id;
    NEW.hash_schema_version := 'legacy-pre-v006';
    NEW.policy_version := 'legacy-pre-v006';
    INSERT INTO saga_intents(intent_id, saga_id, operation, command_id, idempotency_key,
        request_payload, saga_payload, payload_hash, hash_schema_version, issued_generation,
        status, created_at, updated_at)
    VALUES (NEW.intent_id, NEW.saga_id, NEW.operation, NEW.command_id, NEW.idempotency_key,
        NEW.request_payload, NEW.saga_payload, NEW.payload_hash, NEW.hash_schema_version,
        NEW.saga_generation, 'LEGACY_UNVERIFIED', NEW.created_at, NEW.updated_at);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

ALTER TABLE saga_intents ADD CONSTRAINT saga_intents_legacy_no_dispatch CHECK
    (hash_schema_version <> 'legacy-pre-v006' OR status IN ('LEGACY_UNVERIFIED','CLOSED'));

ALTER TABLE saga_intents ADD CONSTRAINT saga_intent_step_identity_unique
    UNIQUE (intent_id, saga_id, operation, command_id, idempotency_key);
ALTER TABLE saga_steps
    DROP CONSTRAINT saga_steps_saga_id_operation_key,
    DROP CONSTRAINT saga_steps_intent_fk,
    ADD CONSTRAINT saga_steps_intent_identity_fk
        FOREIGN KEY (intent_id, saga_id, operation, command_id, idempotency_key)
        REFERENCES saga_intents(intent_id, saga_id, operation, command_id, idempotency_key);

-- Persist only canonical branch literals, including from expand-phase writers.
DROP TRIGGER sagas_normalize_legacy_branch ON sagas;
DROP FUNCTION normalize_legacy_saga_branch();
