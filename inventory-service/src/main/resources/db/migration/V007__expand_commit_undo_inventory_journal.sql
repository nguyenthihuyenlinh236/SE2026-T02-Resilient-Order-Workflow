ALTER TABLE reservations
    DROP CONSTRAINT reservations_status_check,
    ADD COLUMN commit_id VARCHAR(128),
    ADD COLUMN committed_at TIMESTAMPTZ,
    ADD COLUMN undo_id VARCHAR(128),
    ADD COLUMN undone_at TIMESTAMPTZ,
    ADD COLUMN generation BIGINT,
    ADD CONSTRAINT reservations_status_check
        CHECK (status IN ('RESERVED', 'COMMITTED', 'RELEASED', 'REJECTED')),
    ADD CONSTRAINT reservations_generation_positive CHECK (generation > 0),
    ADD CONSTRAINT reservations_commit_undo_shape CHECK (
        (commit_id IS NULL) = (committed_at IS NULL)
        AND (undo_id IS NULL) = (undone_at IS NULL)
        AND (commit_id IS NULL OR generation IS NOT NULL)
        AND (undo_id IS NULL OR committed_at IS NOT NULL AND undone_at >= committed_at)
        AND CASE
            WHEN status = 'COMMITTED' THEN commit_id IS NOT NULL AND undo_id IS NULL AND released_at IS NULL
            WHEN status = 'RELEASED' THEN commit_id IS NULL OR (undo_id IS NOT NULL AND released_at IS NOT NULL)
            ELSE commit_id IS NULL
        END
    );

-- This is a local journal row ID, not evidence of a historical command or intent.
ALTER TABLE inventory_operations
    ADD COLUMN operation_id UUID NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN command_id VARCHAR(128),
    ADD COLUMN intent_id VARCHAR(128),
    ADD COLUMN reservation_id VARCHAR(128),
    ADD COLUMN generation BIGINT,
    ADD COLUMN hash_schema_version VARCHAR(64),
    ADD COLUMN status VARCHAR(32),
    ADD COLUMN reason_code VARCHAR(128),
    ADD COLUMN commit_id VARCHAR(128),
    ADD COLUMN undo_id VARCHAR(128);

-- The legacy RELEASE handlers share keys and snapshots but use different preimages.
-- A stored RELEASE row alone cannot establish which formula was used.
UPDATE inventory_operations
SET hash_schema_version = CASE operation
    WHEN 'RESERVE' THEN 'legacy-reserve-v1'
    WHEN 'CANCEL' THEN 'legacy-cancel-v1'
END
WHERE operation IN ('RESERVE', 'CANCEL');

-- Retain the old invariant for identity-less records while allowing distinct
-- canonical commands on the same order. The key stays globally unique.
CREATE UNIQUE INDEX inventory_operations_legacy_order_operation_uidx
    ON inventory_operations(order_id, operation) WHERE command_id IS NULL;

ALTER TABLE inventory_operations
    ADD CONSTRAINT inventory_operations_idempotency_key_unique UNIQUE (idempotency_key),
    ADD CONSTRAINT inventory_operations_order_operation_command_unique UNIQUE (order_id, operation, command_id),
    DROP CONSTRAINT inventory_operations_order_id_operation_key,
    DROP CONSTRAINT inventory_operations_pkey,
    ADD CONSTRAINT inventory_operations_pkey PRIMARY KEY (operation_id),
    DROP CONSTRAINT inventory_operations_operation_check,
    ADD CONSTRAINT inventory_operations_operation_check
        CHECK (operation IN ('RESERVE', 'RELEASE', 'CANCEL', 'COMMIT', 'UNDO_COMMIT')),
    ADD CONSTRAINT inventory_operations_generation_positive CHECK (generation > 0),
    ADD CONSTRAINT inventory_operations_commit_undo_shape CHECK (
        operation NOT IN ('COMMIT', 'UNDO_COMMIT') OR (
            command_id IS NOT NULL AND intent_id IS NOT NULL AND reservation_id IS NOT NULL
            AND generation IS NOT NULL AND hash_schema_version IS NOT NULL
            AND status IS NOT NULL AND commit_id IS NOT NULL
            AND (undo_id IS NOT NULL) = (operation = 'UNDO_COMMIT')
        )
    );
