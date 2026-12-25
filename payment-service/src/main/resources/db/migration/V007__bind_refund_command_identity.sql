-- Existing rows have no proven command/intent mapping. Leave both fields NULL
-- so they remain readable and cannot authorize a new financial effect.
ALTER TABLE refund_obligations
    ADD COLUMN command_id UUID,
    ADD COLUMN intent_id UUID,
    ADD CONSTRAINT refund_command_identity_pair CHECK ((command_id IS NULL) = (intent_id IS NULL)),
    ADD CONSTRAINT refund_command_id_unique UNIQUE (command_id),
    ADD CONSTRAINT refund_intent_id_unique UNIQUE (intent_id);

CREATE TRIGGER refund_bound_identity_immutable
BEFORE UPDATE ON refund_obligations
FOR EACH ROW WHEN (OLD.command_id IS NOT NULL AND
    ROW(OLD.refund_id, OLD.obligation_id, OLD.successful_attempt_id, OLD.command_id, OLD.intent_id,
        OLD.idempotency_key, OLD.payload_hash, OLD.hash_schema_version, OLD.reason, OLD.amount, OLD.currency)
    IS DISTINCT FROM
    ROW(NEW.refund_id, NEW.obligation_id, NEW.successful_attempt_id, NEW.command_id, NEW.intent_id,
        NEW.idempotency_key, NEW.payload_hash, NEW.hash_schema_version, NEW.reason, NEW.amount, NEW.currency))
EXECUTE FUNCTION reject_payment_history_change();

CREATE TRIGGER refund_bound_identity_no_delete
BEFORE DELETE ON refund_obligations
FOR EACH ROW WHEN (OLD.command_id IS NOT NULL)
EXECUTE FUNCTION reject_payment_history_change();
