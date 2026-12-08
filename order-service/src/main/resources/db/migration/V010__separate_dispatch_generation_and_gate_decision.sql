-- Prior dispatch markers without a proven generation stay unresolved. They must
-- never authorize SEND or Gate after upgrade, including LEGACY_UNVERIFIED rows.
ALTER TABLE saga_intents
    ADD COLUMN dispatch_generation BIGINT,
    ADD CONSTRAINT saga_intents_dispatch_generation_valid CHECK (
        dispatch_generation IS NULL OR
        (dispatch_generation >= GREATEST(1, issued_generation)
         AND status IN ('DISPATCH_AUTHORIZED','CLOSED') AND dispatch_authorized_at IS NOT NULL
         AND hash_schema_version <> 'legacy-pre-v006'));

CREATE FUNCTION preserve_intent_generations() RETURNS trigger AS $$
BEGIN
    IF NEW.issued_generation <> OLD.issued_generation OR
       (OLD.dispatch_generation IS NOT NULL AND
        (NEW.dispatch_generation IS NULL OR NEW.dispatch_generation < OLD.dispatch_generation)) THEN
        RAISE EXCEPTION 'Intent generation history is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER saga_intents_preserve_generations
BEFORE UPDATE OF issued_generation, dispatch_generation ON saga_intents
FOR EACH ROW EXECUTE FUNCTION preserve_intent_generations();

-- Old decisions have no proven authenticated destination. Preserve their rows
-- and identifiers, but only destination-bound rows are eligible for replay/query.
ALTER TABLE gate_invocations
    ADD COLUMN decision_id UUID NOT NULL DEFAULT gen_random_uuid() UNIQUE,
    ADD COLUMN destination_service VARCHAR(128),
    ADD CONSTRAINT gate_invocation_destination_valid
        CHECK (destination_service IN ('inventory-service','payment-service'));

CREATE FUNCTION preserve_gate_decision() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'Gate decision snapshot is immutable' USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER gate_invocations_preserve_decision
BEFORE UPDATE OR DELETE ON gate_invocations
FOR EACH ROW EXECUTE FUNCTION preserve_gate_decision();
