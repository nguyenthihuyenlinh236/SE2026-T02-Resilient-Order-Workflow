-- Preserve V011 rows exactly. Only new decisions have verified hash metadata and creation time.
ALTER TABLE inventory_closure_journal
    ADD COLUMN created_at TIMESTAMPTZ,
    ADD COLUMN hash_schema_version VARCHAR(32),
    ADD COLUMN response_snapshot JSONB,
    ADD CONSTRAINT inventory_closure_exact_binding UNIQUE
        (closure_id, intent_id, command_payload_hash, closure_request_hash, generation, status);

-- NOT VALID avoids inventing provenance for V011 rows. PostgreSQL enforces these checks on new writes.
ALTER TABLE inventory_closure_journal
    ADD CONSTRAINT inventory_closure_metadata CHECK (
        hash_schema_version IS NOT NULL AND hash_schema_version = 'canonical-v1'
        AND closure_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'
        AND resource_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'
        AND (effect_id IS NULL OR effect_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$')
        AND created_at IS NOT NULL AND updated_at >= created_at
        AND response_snapshot IS NOT NULL AND jsonb_typeof(response_snapshot) = 'object'
    ) NOT VALID;

CREATE FUNCTION inventory_closure_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.created_at := NEW.updated_at;
    ELSIF NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.hash_schema_version IS DISTINCT FROM OLD.hash_schema_version THEN
        RAISE EXCEPTION 'Closure creation and hash version are immutable';
    END IF;
    NEW.response_snapshot := jsonb_build_object(
        'closureId', NEW.closure_id, 'status', NEW.status, 'effectId', NEW.effect_id,
        'reasonCode', NEW.reason_code,
        'closedAt', to_char(NEW.closed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'));
    RETURN NEW;
END;
$$;

-- Fires after inventory_closure_history, which protects the final outcome and preserves the old observation.
CREATE TRIGGER inventory_closure_snapshot BEFORE INSERT OR UPDATE ON inventory_closure_journal
    FOR EACH ROW EXECUTE FUNCTION inventory_closure_snapshot();

ALTER TABLE inventory_closure_tombstones
    ADD COLUMN intent_id UUID,
    ADD COLUMN command_payload_hash VARCHAR(64),
    ADD COLUMN closure_request_hash VARCHAR(64),
    ADD CONSTRAINT inventory_tombstone_identity CHECK (
        intent_id IS NOT NULL AND command_payload_hash IS NOT NULL AND closure_request_hash IS NOT NULL
    ) NOT VALID,
    ADD CONSTRAINT inventory_tombstone_exact_binding FOREIGN KEY
        (closure_id, intent_id, command_payload_hash, closure_request_hash, closed_generation, closure_status)
        REFERENCES inventory_closure_journal
        (closure_id, intent_id, command_payload_hash, closure_request_hash, generation, status);
