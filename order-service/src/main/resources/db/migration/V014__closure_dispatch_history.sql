CREATE TABLE closure_dispatch_bindings (
    c_intent_id uuid PRIMARY KEY REFERENCES saga_intents,
    c_command_id uuid NOT NULL UNIQUE,
    o_intent_id uuid NOT NULL UNIQUE REFERENCES saga_intents,
    o_command_id uuid NOT NULL,
    saga_id uuid NOT NULL REFERENCES sagas,
    order_id varchar(128) NOT NULL REFERENCES orders,
    closure_id varchar(128) NOT NULL UNIQUE,
    closure_key varchar(512) NOT NULL UNIQUE,
    original_key varchar(512) NOT NULL,
    original_operation text NOT NULL,
    destination_service text NOT NULL,
    original_payload_hash text NOT NULL CHECK (original_payload_hash ~ '^[0-9a-f]{64}$'),
    closure_request_hash text NOT NULL CHECK (closure_request_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version text NOT NULL DEFAULT 'canonical-v1' CHECK (hash_schema_version='canonical-v1'),
    attempt_id uuid, obligation_id uuid, owner_principal_id varchar(128), resource_id varchar(128),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (c_intent_id<>o_intent_id AND c_command_id<>o_command_id),
    CHECK ((original_operation='CAPTURE' AND destination_service='payment-service'
            AND attempt_id IS NOT NULL AND obligation_id IS NOT NULL AND owner_principal_id IS NOT NULL AND resource_id IS NULL)
        OR (original_operation IN ('RESERVE','COMMIT','CANCEL') AND destination_service='inventory-service'
            AND attempt_id IS NULL AND obligation_id IS NULL AND owner_principal_id IS NULL AND resource_id IS NOT NULL))
);
CREATE TABLE closure_dispatch_sends (
    send_attempt_id uuid PRIMARY KEY REFERENCES saga_attempts,
    c_intent_id uuid NOT NULL REFERENCES closure_dispatch_bindings,
    generation bigint NOT NULL CHECK (generation>0),
    original_dispatch_generation bigint NOT NULL CHECK (original_dispatch_generation BETWEEN 1 AND generation),
    authorized_at timestamptz NOT NULL
);
CREATE INDEX closure_send_history ON closure_dispatch_sends(c_intent_id,generation);
CREATE TABLE closure_gate_bindings (
    invocation_id uuid PRIMARY KEY REFERENCES gate_invocations(invocation_id),
    c_intent_id uuid NOT NULL REFERENCES closure_dispatch_bindings
);
CREATE INDEX closure_gate_history ON closure_gate_bindings(c_intent_id,invocation_id);
CREATE TABLE closure_evidence_bindings (
    evidence_id uuid PRIMARY KEY REFERENCES verified_evidence,
    c_intent_id uuid NOT NULL REFERENCES closure_dispatch_bindings,
    closure_generation bigint NOT NULL CHECK (closure_generation>0),
    resource_version varchar(64) NOT NULL,
    closure_request_hash text NOT NULL CHECK (closure_request_hash ~ '^[0-9a-f]{64}$'),
    closed_generation bigint CHECK (closed_generation=closure_generation)
);

CREATE FUNCTION check_closure_pair() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM saga_intents c JOIN saga_intents i USING(saga_id)
        JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
        LEFT JOIN payment_attempts a ON a.intent_id=i.intent_id
        LEFT JOIN payment_obligations p ON p.obligation_id=a.obligation_id AND p.order_id=o.order_id
        WHERE c.intent_id=NEW.c_intent_id AND i.intent_id=NEW.o_intent_id
        AND c.command_id=NEW.c_command_id AND i.command_id=NEW.o_command_id
        AND c.saga_id=NEW.saga_id AND o.order_id=NEW.order_id
        AND c.operation='CLOSURE' AND i.operation=NEW.original_operation
        AND i.dispatch_generation IS NOT NULL AND i.status='DISPATCH_AUTHORIZED'
        AND c.payload_hash=NEW.original_payload_hash AND i.payload_hash=c.payload_hash
        AND c.hash_schema_version=NEW.hash_schema_version AND i.hash_schema_version=NEW.hash_schema_version
        AND c.idempotency_key=NEW.closure_key AND i.idempotency_key=NEW.original_key
        AND NEW.original_key=CASE i.operation
            WHEN 'RESERVE' THEN 'reserve:'||o.order_id||':v1'
            WHEN 'CANCEL' THEN 'inventory:cancel:'||o.order_id||':v1'
            WHEN 'COMMIT' THEN 'inventory:commit:'||o.order_id||':'||o.reservation_id||':v1'
            WHEN 'CAPTURE' THEN 'payment:capture:'||p.obligation_id||':'||a.attempt_id||':v1' END
        AND NEW.closure_key='closure:'||NEW.destination_service||':'||i.operation||':'||
            i.command_id||':'||COALESCE(NEW.resource_id,NEW.attempt_id::text)||':v1'
        -- The ten stable values are strings or null. Their ASCII keys sort in JCS order.
        AND NEW.closure_request_hash=(SELECT encode(sha256(convert_to(
                '{'||string_agg(to_json(k)::text||':'||v::text,',' ORDER BY k COLLATE "C")||'}','UTF8')),'hex')
                FROM jsonb_each(c.request_payload) AS stable(k,v))
        AND c.request_payload=jsonb_build_object('closureId',NEW.closure_id,'orderId',o.order_id,
           'intentId',i.intent_id,'commandId',i.command_id,'operation',i.operation,'payloadHash',i.payload_hash,
           'attemptId',NEW.attempt_id,'obligationId',NEW.obligation_id,'ownerPrincipalId',NEW.owner_principal_id,
           'resourceId',NEW.resource_id)
        AND (i.operation='CAPTURE' AND a.attempt_id=NEW.attempt_id AND p.obligation_id=NEW.obligation_id
             AND p.owner_principal_id=NEW.owner_principal_id AND o.owner_principal_id=NEW.owner_principal_id
          OR i.operation='CANCEL' AND NEW.resource_id=o.order_id
          OR i.operation IN ('RESERVE','COMMIT') AND NEW.resource_id=o.reservation_id)
    ) THEN RAISE EXCEPTION 'Invalid Closure pair'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER check_closure_pair BEFORE INSERT ON closure_dispatch_bindings
    FOR EACH ROW EXECUTE FUNCTION check_closure_pair();

-- Both legacy and durable SEND writers pass this boundary.
CREATE FUNCTION fence_closure_send() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid;
BEGIN
    SELECT intent_id INTO target FROM saga_steps WHERE step_id=NEW.step_id;
    IF EXISTS (SELECT FROM closure_dispatch_bindings b JOIN closure_dispatch_sends USING(c_intent_id)
               WHERE b.o_intent_id=target) THEN RAISE EXCEPTION 'Original frozen by Closure'; END IF;
    INSERT INTO closure_dispatch_sends
        SELECT NEW.attempt_id,b.c_intent_id,NEW.slot_generation,i.dispatch_generation,NEW.started_at
        FROM closure_dispatch_bindings b JOIN saga_intents i ON i.intent_id=b.o_intent_id
        WHERE b.c_intent_id=target;
    RETURN NEW;
END $$;
CREATE TRIGGER fence_closure_send AFTER INSERT ON saga_attempts
    FOR EACH ROW WHEN (NEW.kind='SEND') EXECUTE FUNCTION fence_closure_send();

CREATE FUNCTION immutable_closure_history() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE occupied boolean;
BEGIN
    IF TG_OP='TRUNCATE' THEN
        EXECUTE format('SELECT EXISTS(SELECT FROM %I)',TG_TABLE_NAME) INTO occupied;
        IF NOT occupied THEN RETURN NULL; END IF;
    END IF;
    RAISE EXCEPTION 'Closure history is append-only';
END $$;
DO $$
DECLARE rel text;
BEGIN
    FOREACH rel IN ARRAY ARRAY['closure_dispatch_bindings','closure_dispatch_sends',
                               'closure_gate_bindings','closure_evidence_bindings'] LOOP
        EXECUTE format('CREATE TRIGGER immutable_history BEFORE UPDATE OR DELETE OR TRUNCATE ON %I
                        FOR EACH STATEMENT EXECUTE FUNCTION immutable_closure_history()',rel);
    END LOOP;
END $$;

CREATE FUNCTION check_closure_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME='closure_gate_bindings' THEN
        IF NOT EXISTS (SELECT FROM gate_invocations g JOIN closure_dispatch_bindings b ON b.c_intent_id=g.intent_id
            WHERE g.invocation_id=NEW.invocation_id AND b.c_intent_id=NEW.c_intent_id
            AND g.destination_service=b.destination_service AND (g.decision='DENIED' OR EXISTS (
                SELECT FROM closure_dispatch_sends d WHERE d.c_intent_id=b.c_intent_id AND d.generation=g.generation)))
        THEN RAISE EXCEPTION 'Invalid Closure decision history'; END IF;
    ELSIF TG_TABLE_NAME='closure_dispatch_sends' THEN
        IF NOT EXISTS (SELECT FROM saga_attempts a JOIN saga_steps st USING(step_id)
            JOIN closure_dispatch_bindings b ON st.intent_id=b.c_intent_id
            JOIN saga_intents c ON c.intent_id=b.c_intent_id JOIN saga_intents i ON i.intent_id=b.o_intent_id
            WHERE a.attempt_id=NEW.send_attempt_id AND a.kind='SEND' AND st.operation='CLOSURE'
            AND b.c_intent_id=NEW.c_intent_id AND c.dispatch_generation=NEW.generation
            AND a.slot_generation=NEW.generation AND i.dispatch_generation=NEW.original_dispatch_generation)
        THEN RAISE EXCEPTION 'Invalid Closure SEND history'; END IF;
    ELSE
        IF NOT EXISTS (SELECT FROM verified_evidence e JOIN closure_dispatch_bindings b ON b.o_intent_id=e.intent_id
            JOIN saga_intents i ON i.intent_id=b.o_intent_id
            JOIN closure_gate_bindings l ON l.c_intent_id=b.c_intent_id JOIN gate_invocations g USING(invocation_id)
            WHERE b.c_intent_id=NEW.c_intent_id AND e.evidence_id=NEW.evidence_id
            AND e.source_service=b.destination_service AND e.command_id=b.o_command_id
            AND e.command_payload_hash=b.original_payload_hash AND e.closure_id=b.closure_id AND e.closure_key=b.closure_key
            AND e.evidence_version=NEW.resource_version AND b.closure_request_hash=NEW.closure_request_hash
            AND e.closure_generation=NEW.closure_generation AND g.generation=NEW.closure_generation
            AND g.decision='ACCEPTED' AND ((e.status='NO_EFFECT' AND NEW.closed_generation IS NOT NULL
                AND NEW.closed_generation>=i.dispatch_generation AND e.closure_closed_at IS NOT NULL)
                OR (e.status IN ('EFFECT_FOUND','EFFECT_UNRESOLVED') AND NEW.closed_generation IS NULL)))
        THEN RAISE EXCEPTION 'Invalid Closure proof history'; END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER check_gate_link BEFORE INSERT ON closure_gate_bindings
    FOR EACH ROW EXECUTE FUNCTION check_closure_history();
CREATE TRIGGER check_send_link BEFORE INSERT ON closure_dispatch_sends
    FOR EACH ROW EXECUTE FUNCTION check_closure_history();
CREATE TRIGGER check_evidence_link BEFORE INSERT ON closure_evidence_bindings
    FOR EACH ROW EXECUTE FUNCTION check_closure_history();

-- Observation history remains readable. Only current coverage can satisfy a transition.
CREATE VIEW covered_order_evidence AS
SELECT e.* FROM verified_evidence e
WHERE e.status <> 'NO_EFFECT'
   OR (e.closure_closed_at IS NOT NULL AND EXISTS (
       SELECT FROM saga_intents i WHERE i.intent_id=e.intent_id AND i.command_id=e.command_id
         AND e.command_payload_hash=i.payload_hash AND e.closure_generation>=i.dispatch_generation
         AND EXISTS (SELECT FROM closure_evidence_bindings l JOIN closure_dispatch_bindings b USING(c_intent_id)
             WHERE l.evidence_id=e.evidence_id AND b.o_intent_id=i.intent_id
               AND l.closed_generation=e.closure_generation AND l.closure_request_hash=b.closure_request_hash)));
