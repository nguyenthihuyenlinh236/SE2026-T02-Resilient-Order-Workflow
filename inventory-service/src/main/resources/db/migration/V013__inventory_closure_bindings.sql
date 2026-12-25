-- Stable local identity for authenticated Closure decisions (DB15 ?14.5.2).
-- V011/V012 rows have no C UUIDs and cannot be backfilled from O.
CREATE TABLE inventory_closure_bindings (
    closure_id VARCHAR(128) PRIMARY KEY CHECK (closure_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    closure_intent_id UUID NOT NULL UNIQUE,
    closure_command_id UUID NOT NULL UNIQUE,
    original_intent_id UUID NOT NULL UNIQUE,
    original_command_id UUID NOT NULL,
    order_id VARCHAR(128) NOT NULL REFERENCES inventory_order_guards(order_id),
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('RESERVE', 'COMMIT', 'CANCEL')),
    resource_id VARCHAR(128) NOT NULL CHECK (resource_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    original_key VARCHAR(512) NOT NULL CHECK (btrim(original_key) <> ''),
    closure_key VARCHAR(512) NOT NULL UNIQUE,
    original_payload_hash VARCHAR(64) NOT NULL CHECK (original_payload_hash ~ '^[0-9a-f]{64}$'),
    closure_request_hash VARCHAR(64) NOT NULL CHECK (closure_request_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version VARCHAR(32) NOT NULL CHECK (hash_schema_version = 'canonical-v1'),
    CHECK (closure_intent_id <> original_intent_id AND closure_command_id <> original_command_id),
    CHECK (original_key = CASE operation
        WHEN 'RESERVE' THEN 'reserve:' || order_id || ':v1'
        WHEN 'COMMIT' THEN 'inventory:commit:' || order_id || ':' || resource_id || ':v1'
        WHEN 'CANCEL' THEN 'inventory:cancel:' || order_id || ':v1'
    END),
    CHECK (operation <> 'CANCEL' OR resource_id = order_id),
    CHECK (closure_key = 'closure:inventory-service:' || operation || ':' || original_command_id || ':' || resource_id || ':v1')
);

CREATE TRIGGER inventory_closure_binding_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON inventory_closure_bindings
    FOR EACH STATEMENT EXECUTE FUNCTION reject_inventory_journal_proof_change();
