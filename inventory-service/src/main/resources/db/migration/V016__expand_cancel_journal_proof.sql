-- The two V014 triggers remain the only registry writers.
SET LOCAL lock_timeout = '5s';
LOCK TABLE inventory_operations, inventory_journal_proof_history
  IN SHARE ROW EXCLUSIVE MODE;

-- Compare both directions, including multiplicity. Never repair history on upgrade.
DO $$
BEGIN
  IF EXISTS (
    WITH expected AS (
      SELECT intent_id, command_id, operation, reservation_id, resource_version, evidence_id
      FROM inventory_journal_proof_history
      UNION ALL
      SELECT b.original_intent_id, b.original_command_id, b.operation, b.resource_id,
             p.resource_version, p.evidence_id
      FROM inventory_closure_proof_versions p
      JOIN inventory_closure_bindings b USING (closure_id)
    ), registered AS (
      SELECT intent_id, command_id, operation, resource_id, resource_version, evidence_id
      FROM inventory_proof_versions
    )
    (TABLE expected EXCEPT ALL TABLE registered)
    UNION ALL
    (TABLE registered EXCEPT ALL TABLE expected)
  ) THEN
    RAISE EXCEPTION 'Inventory proof registry differs from history' USING ERRCODE = '23514';
  END IF;
END;
$$;

ALTER TABLE inventory_journal_proof_history
  ADD COLUMN cancel_order_id varchar(128),
  ALTER COLUMN reservation_id DROP NOT NULL,
  DROP CONSTRAINT inventory_journal_proof_history_operation_check,
  ADD CONSTRAINT inventory_journal_proof_history_operation_check
    CHECK (operation IN ('RESERVE','COMMIT','RELEASE','CANCEL')),
  ADD CONSTRAINT ijph_cancel_guard_fk FOREIGN KEY (cancel_order_id)
    REFERENCES inventory_order_guards(order_id) ON DELETE RESTRICT,
  ADD CONSTRAINT ijph_resource_shape CHECK ((
    CASE WHEN operation='CANCEL' THEN
      cancel_order_id IS NOT NULL AND
      ( (reservation_id IS NULL AND
         result = '{"reservationStatus":"NOT_CREATED"}'::jsonb)
        OR
        (reservation_id IS NOT NULL AND
         reservation_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$' AND
         result IN ('{"reservationStatus":"RELEASED"}'::jsonb,
                    '{"reservationStatus":"REJECTED"}'::jsonb)) )
    ELSE cancel_order_id IS NULL AND reservation_id IS NOT NULL END
  ) IS TRUE);

CREATE UNIQUE INDEX ijph_cancel_order_version_uq
  ON inventory_journal_proof_history(cancel_order_id,resource_version)
  WHERE operation='CANCEL';

CREATE OR REPLACE FUNCTION inventory_index_normal_proof()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  rid varchar(128);
BEGIN
  rid := NEW.reservation_id;
  IF NEW.operation='CANCEL' THEN
    rid := NEW.cancel_order_id;
    IF NOT EXISTS (
      SELECT 1 FROM inventory_operations j
      JOIN inventory_order_guards g ON g.order_id=j.order_id
      WHERE j.operation_id=NEW.operation_id AND j.operation='CANCEL'
        AND j.order_id=rid AND j.intent_id=NEW.intent_id::text
        AND j.command_id=NEW.command_id::text
        AND j.reservation_id IS NOT DISTINCT FROM NEW.reservation_id
        AND j.idempotency_key='inventory:cancel:'||rid||':v1'
        AND j.hash_schema_version='canonical-v1'
        AND j.payload_hash ~ '^[0-9a-f]{64}$' AND j.generation>0
        AND j.status='CANCELLATION_RECORDED' AND j.reason_code IS NULL
        AND j.completed_at=NEW.observed_at AND g.cancellation_recorded
        AND j.response_payload->>'orderId'=rid
        AND j.response_payload->>'status'=j.status
        AND j.response_payload->>'idempotencyKey'=j.idempotency_key
        AND j.response_payload->'reservationId' =
            COALESCE(to_jsonb(NEW.reservation_id),'null'::jsonb)
        AND j.response_payload->'reservationStatus'=NEW.result->'reservationStatus'
        AND (j.response_payload->>'cancelledAt')::timestamptz=g.cancelled_at
    ) THEN
      RAISE EXCEPTION 'Invalid CANCEL proof binding' USING ERRCODE='23514';
    END IF;
  END IF;
  INSERT INTO inventory_proof_versions
    (intent_id,command_id,operation,resource_id,resource_version,evidence_id)
  VALUES (NEW.intent_id,NEW.command_id,NEW.operation,rid,
          NEW.resource_version,NEW.evidence_id);
  RETURN NEW;
END;
$$;

CREATE TRIGGER inventory_cancel_journal_immutable
BEFORE UPDATE OR DELETE ON inventory_operations
FOR EACH ROW WHEN (OLD.operation='CANCEL' AND OLD.hash_schema_version='canonical-v1')
EXECUTE FUNCTION reject_inventory_journal_proof_change();
