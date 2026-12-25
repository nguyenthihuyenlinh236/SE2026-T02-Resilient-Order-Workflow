-- DB15 §14.3: the Order guard exists even when the Reservation does not.
CREATE TABLE inventory_closure_journal (
    closure_id VARCHAR(128) PRIMARY KEY CHECK (btrim(closure_id) <> ''),
    idempotency_key VARCHAR(512) NOT NULL UNIQUE,
    order_id VARCHAR(128) NOT NULL REFERENCES inventory_order_guards(order_id),
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('RESERVE','COMMIT','CANCEL')),
    resource_id VARCHAR(128) NOT NULL CHECK (btrim(resource_id) <> ''),
    intent_id UUID NOT NULL,
    command_id UUID NOT NULL,
    command_payload_hash VARCHAR(64) NOT NULL CHECK (command_payload_hash ~ '^[0-9a-f]{64}$'),
    closure_request_hash VARCHAR(64) NOT NULL CHECK (closure_request_hash ~ '^[0-9a-f]{64}$'),
    generation BIGINT NOT NULL CHECK (generation > 0),
    status VARCHAR(24) NOT NULL,
    effect_id VARCHAR(128),
    reason_code VARCHAR(128),
    closed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    prior_unresolved JSONB,
    required_tombstone VARCHAR(128) GENERATED ALWAYS AS
        (CASE WHEN status = 'NO_EFFECT' THEN closure_id END) STORED,
    CHECK (operation <> 'CANCEL' OR resource_id = order_id),
    CHECK (idempotency_key = 'closure:inventory-service:' || operation || ':' || command_id || ':' || resource_id || ':v1'),
    CHECK ((status = 'EFFECT_FOUND' AND effect_id IS NOT NULL AND btrim(effect_id) <> '' AND closed_at IS NOT NULL)
        OR (status = 'EFFECT_UNRESOLVED' AND effect_id IS NULL AND closed_at IS NULL)
        OR (status = 'NO_EFFECT' AND effect_id IS NULL AND closed_at IS NOT NULL)),
    UNIQUE (order_id, operation, command_id, resource_id),
    UNIQUE (closure_id, order_id, operation, command_id, resource_id, generation, status)
);
CREATE INDEX inventory_closure_recovery ON inventory_closure_journal(status, updated_at);

-- H, K and intent_id are read from the bound journal, never reconstructed from the fence.
CREATE TABLE inventory_closure_tombstones (
    closure_id VARCHAR(128) PRIMARY KEY,
    order_id VARCHAR(128) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    command_id UUID NOT NULL,
    resource_id VARCHAR(128) NOT NULL,
    closed_generation BIGINT NOT NULL CHECK (closed_generation > 0),
    closure_status VARCHAR(24) GENERATED ALWAYS AS ('NO_EFFECT'::varchar(24)) STORED,
    UNIQUE (order_id, operation, command_id, resource_id),
    FOREIGN KEY (closure_id, order_id, operation, command_id, resource_id, closed_generation, closure_status)
        REFERENCES inventory_closure_journal(closure_id, order_id, operation, command_id, resource_id, generation, status)
);
-- A NO_EFFECT journal is not committable without its matching fence.
ALTER TABLE inventory_closure_journal ADD CONSTRAINT inventory_no_effect_requires_tombstone
    FOREIGN KEY (required_tombstone) REFERENCES inventory_closure_tombstones(closure_id)
    DEFERRABLE INITIALLY DEFERRED;

CREATE FUNCTION inventory_preserve_closure() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.prior_unresolved IS NOT NULL THEN
            RAISE EXCEPTION 'Closure history cannot be supplied on insert';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND TG_TABLE_NAME = 'inventory_closure_journal' THEN
        IF OLD.status = 'EFFECT_UNRESOLVED' AND NEW.status IN ('EFFECT_FOUND','NO_EFFECT')
           AND NEW.generation >= OLD.generation
           AND (NEW.closure_id, NEW.idempotency_key, NEW.order_id, NEW.operation, NEW.command_id,
                NEW.resource_id, NEW.intent_id, NEW.command_payload_hash, NEW.closure_request_hash)
             = (OLD.closure_id, OLD.idempotency_key, OLD.order_id, OLD.operation, OLD.command_id,
                OLD.resource_id, OLD.intent_id, OLD.command_payload_hash, OLD.closure_request_hash) THEN
            NEW.prior_unresolved := to_jsonb(OLD);
            NEW.updated_at := clock_timestamp();
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'Inventory Closure identity and final history are immutable';
END;
$$;

CREATE TRIGGER inventory_closure_history BEFORE INSERT OR UPDATE OR DELETE ON inventory_closure_journal
    FOR EACH ROW EXECUTE FUNCTION inventory_preserve_closure();
CREATE TRIGGER inventory_closure_fence BEFORE UPDATE OR DELETE ON inventory_closure_tombstones
    FOR EACH ROW EXECUTE FUNCTION inventory_preserve_closure();
