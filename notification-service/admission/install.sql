-- Executed only inside the locked, pinned H04 transaction.
CREATE ROLE notification_fence_reader NOLOGIN NOINHERIT;
CREATE ROLE notification_ref_finalizer NOLOGIN NOINHERIT;
GRANT USAGE ON SCHEMA notification TO notification_fence_reader, notification_ref_finalizer;

CREATE TABLE notification.quarantine_admission (
    write_identity text COLLATE "C" PRIMARY KEY CHECK (write_identity ~ '^[0-9a-f]{64}$'),
    quarantine_id uuid NOT NULL UNIQUE,
    locator text COLLATE "C" NOT NULL UNIQUE CHECK (locator = 'qobj/v1/' || write_identity || '.bin'),
    write_attempt_id uuid NOT NULL UNIQUE CHECK (write_attempt_id::text ~ '^.{14}4...-[89ab]'),
    fingerprint text COLLATE "C" NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    byte_size bigint NOT NULL CHECK (byte_size > 0),
    event_id text COLLATE "C",
    stable jsonb NOT NULL,
    key_id text COLLATE "C" NOT NULL CHECK (key_id ~ '^[A-Za-z0-9_-]{1,64}$'),
    format_version integer NOT NULL CHECK (format_version = 2),
    state text NOT NULL DEFAULT 'RESERVED',
    reserved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    committed_at timestamptz,
    CHECK ((state = 'RESERVED' AND committed_at IS NULL) OR
           (state = 'COMMITTED' AND committed_at IS NOT NULL AND committed_at >= reserved_at)),
    CHECK (quarantine_id = encode(set_byte(set_byte(decode(left(write_identity,32),'hex'),
        6, (get_byte(decode(write_identity,'hex'),6) & 15) | 128),
        8, (get_byte(decode(write_identity,'hex'),8) & 63) | 128),'hex')::uuid)
);
ALTER TABLE notification.quarantine_admission OWNER TO notification_migrator;
REVOKE ALL ON notification.quarantine_admission FROM PUBLIC;
GRANT SELECT(quarantine_id) ON notification.quarantine_admission TO notification_fence_reader;
GRANT SELECT(write_identity,quarantine_id,locator,write_attempt_id,fingerprint,byte_size,event_id,
             stable,key_id,format_version,state), UPDATE(state,committed_at)
    ON notification.quarantine_admission TO notification_ref_finalizer;
GRANT INSERT(quarantine_id,event_id,reason,raw_body_ref,fingerprint,byte_size,amqp_metadata,
             observed_at,recorded_at,retain_until)
    ON notification.notification_quarantine TO notification_ref_finalizer;

CREATE FUNCTION notification.has_fence(uuid) RETURNS boolean
LANGUAGE sql VOLATILE STRICT SECURITY DEFINER SET lock_timeout = '5s' SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (SELECT 1 FROM notification.quarantine_admission WHERE quarantine_id = $1)
$$;

CREATE FUNCTION notification.guard_quarantine() RETURNS trigger
LANGUAGE plpgsql VOLATILE SECURITY INVOKER SET lock_timeout = '5s' SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' OR current_setting('transaction_isolation') <> 'read committed'
       OR current_setting('statement_timeout') = '0' THEN
        RAISE EXCEPTION 'immutable quarantine or unsupported isolation';
    END IF;
    IF NEW.raw_body_ref IS NOT NULL THEN
        IF current_user <> 'notification_ref_finalizer' THEN
            RAISE EXCEPTION 'external reference denied';
        END IF;
    ELSIF current_user <> 'notification_app' THEN
        RAISE EXCEPTION 'inline writer denied';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(NEW.quarantine_id::text, 0));
    IF NEW.raw_body_ref IS NULL THEN
        IF notification.has_fence(NEW.quarantine_id) IS NOT FALSE THEN
            RAISE EXCEPTION 'inline conflict';
        END IF;
    ELSIF NOT EXISTS (
        SELECT 1 FROM notification.quarantine_admission a
        WHERE a.quarantine_id = NEW.quarantine_id AND a.locator = NEW.raw_body_ref
          AND a.state = 'RESERVED' AND a.write_attempt_id::text =
              NEW.amqp_metadata #>> '{oversized_fixture_v1,write_attempt_id}'
    ) THEN
        RAISE EXCEPTION 'unreserved reference';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION notification.guard_admission() RETURNS trigger
LANGUAGE plpgsql VOLATILE SECURITY INVOKER SET lock_timeout = '5s' SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND current_user = 'notification_ref_finalizer'
       AND OLD.state = 'RESERVED' AND NEW.state = 'COMMITTED'
       AND to_jsonb(OLD) - 'state' - 'committed_at' = to_jsonb(NEW) - 'state' - 'committed_at' THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'immutable admission';
END;
$$;

CREATE FUNCTION notification.admit(
    p_w text, p_fingerprint text, p_size bigint, p_event_id text,
    p_format integer, p_key_id text, p_stable jsonb, p_write_attempt uuid
) RETURNS void LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET lock_timeout = '5s' SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    wire CONSTANT text := '^[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}$';
    hex64 CONSTANT text := '^[0-9a-f]{64}$';
    properties CONSTANT text[] := ARRAY[
        'exchange', 'routing_key', 'content_type', 'content_encoding', 'amqp_type',
        'delivery_mode', 'message_id', 'correlation_id', 'expiration', 'header.schemaVersion'
    ];
    keys CONSTANT text[] := properties || ARRAY[
        'consumer', 'stable_property_digest', 'body_event_status', 'body_event_id', 'broker_id_relation'
    ];
    name text;
    property_bytes bytea := ''::bytea;
    first_seven bytea;
    digest text;
    framed bytea := ''::bytea;
    field jsonb;
    kind text;
    val text;
    relation text;
    prefix bytea;
    derived_id uuid;
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed'
       OR current_setting('statement_timeout') = '0'
       OR p_stable ->> 'body_event_status' = 'LIMIT_UNVERIFIED' THEN
        RAISE EXCEPTION 'unsupported admission';
    END IF;
    IF (p_w COLLATE "C" ~ hex64 AND p_fingerprint COLLATE "C" ~ hex64
        AND p_size > 0 AND p_format = 2 AND p_write_attempt IS NOT NULL
        AND p_key_id COLLATE "C" ~ '^[A-Za-z0-9_-]{1,64}$'
        AND (p_event_id IS NULL OR p_event_id COLLATE "C" ~ wire)
        AND jsonb_typeof(p_stable) = 'object') IS NOT TRUE THEN
        RAISE EXCEPTION 'invalid binding';
    END IF;

    -- The fixture supplies the typed digest. JSONB serialization is not its preimage.
    IF (p_stable ?& keys AND p_stable - keys = '{}'::jsonb
        AND p_stable -> 'consumer' = '"notification.order-events.v1"'::jsonb
        AND jsonb_typeof(p_stable -> 'stable_property_digest') = 'string'
        AND (p_stable ->> 'stable_property_digest') COLLATE "C" ~ hex64
        AND p_stable -> 'body_event_id' = coalesce(to_jsonb(p_event_id), 'null'::jsonb)
        AND CASE WHEN p_event_id IS NULL THEN
            p_stable ->> 'body_event_status' IN ('MISSING','INVALID','DUPLICATE','MALFORMED')
            ELSE p_stable ->> 'body_event_status' = 'UNIQUE' END) IS NOT TRUE THEN
        RAISE EXCEPTION 'invalid binding';
    END IF;

    FOREACH name IN ARRAY properties LOOP
        field := p_stable -> name;
        IF jsonb_typeof(field) <> 'object' THEN
            RAISE EXCEPTION 'invalid binding';
        END IF;
        IF (jsonb_typeof(field -> 'kind') = 'string' AND jsonb_typeof(field -> 'value') = 'string'
            AND field - 'kind' - 'value' = '{}'::jsonb) IS NOT TRUE THEN
            RAISE EXCEPTION 'invalid binding';
        END IF;
        kind := field ->> 'kind';
        val := field ->> 'value';
        IF NOT (CASE
            WHEN kind = 'NULL' THEN val = ''
            WHEN name IN ('delivery_mode', 'header.schemaVersion') AND kind = 'INT' THEN
                val COLLATE "C" ~ '^(0|-?[1-9][0-9]{0,18})$'
                AND pg_input_is_valid(val, CASE name WHEN 'delivery_mode' THEN 'int4' ELSE 'int8' END)
            WHEN name = 'delivery_mode' THEN false
            WHEN name = 'header.schemaVersion' THEN
                (kind = 'ABSENT' AND val = '') OR
                (kind = 'INVALID' AND val COLLATE "C" ~ '^(EMPTY:|SAFE:[A-Za-z0-9_./-]{1,128}|REDACTED_SHA256:[0-9a-f]{64})$')
            WHEN kind = 'EMPTY' THEN val = ''
            WHEN kind = 'REDACTED_SHA256' THEN val COLLATE "C" ~ hex64
            WHEN kind = 'SAFE' AND name = 'message_id' THEN val COLLATE "C" ~ wire
            WHEN kind = 'SAFE' THEN val COLLATE "C" ~ '^[A-Za-z0-9_./-]{1,128}$'
            ELSE false
        END) THEN
            RAISE EXCEPTION 'invalid binding';
        END IF;

        -- F02: u8 ASCII type length, type, u32 BE length, exact bytes.
        property_bytes := property_bytes || set_byte(decode('00','hex'),0,length(kind))
            || convert_to(kind,'UTF8') || int4send(octet_length(val)) || convert_to(val,'UTF8');
        IF name = 'message_id' THEN
            first_seven := property_bytes;
            relation := CASE
                WHEN kind = 'NULL' THEN 'MISSING'
                WHEN kind <> 'SAFE' THEN 'INVALID'
                WHEN p_event_id IS NULL THEN 'UNDETERMINED'
                WHEN val COLLATE "C" = p_event_id THEN 'MATCH'
                ELSE 'MISMATCH'
            END;
        END IF;
    END LOOP;
    IF p_stable -> 'broker_id_relation' IS DISTINCT FROM to_jsonb(relation) THEN
        RAISE EXCEPTION 'invalid binding';
    END IF;

    digest := encode(sha256(property_bytes),'hex');
    FOREACH val IN ARRAY ARRAY['notification-oversized-write-v1','notification.order-events.v1',
                               digest,'OVERSIZED',p_fingerprint] LOOP
        framed := framed || decode('0454455854','hex') || int4send(octet_length(val)) || convert_to(val,'UTF8');
        IF val = 'notification.order-events.v1' THEN framed := framed || first_seven; END IF;
    END LOOP;
    framed := framed || decode('0453495a45','hex') || int4send(8) || int8send(p_size);
    IF digest IS DISTINCT FROM p_stable ->> 'stable_property_digest'
       OR encode(sha256(framed),'hex') IS DISTINCT FROM p_w THEN
        RAISE EXCEPTION 'invalid typed identity';
    END IF;

    -- UUIDv8 is only a lookup key. Match the full W in both locator and metadata.
    prefix := decode(left(p_w, 32), 'hex');
    prefix := set_byte(prefix, 6, (get_byte(prefix, 6) & 15) | 128);
    prefix := set_byte(prefix, 8, (get_byte(prefix, 8) & 63) | 128);
    derived_id := encode(prefix, 'hex')::uuid;

    PERFORM pg_advisory_xact_lock(hashtextextended(derived_id::text, 0));
    IF EXISTS (SELECT 1 FROM notification.notification_quarantine q
        WHERE q.quarantine_id = derived_id OR q.raw_body_ref = 'qobj/v1/' || p_w || '.bin'
           OR q.amqp_metadata #>> '{oversized_fixture_v1,write_identity}' = p_w
           OR q.amqp_metadata #>> '{oversized_fixture_v1,write_attempt_id}' = p_write_attempt::text)
       OR EXISTS (SELECT 1 FROM notification.quarantine_admission
        WHERE quarantine_id = derived_id OR write_identity = p_w OR write_attempt_id = p_write_attempt) THEN
        RAISE EXCEPTION 'admission conflict';
    END IF;
    INSERT INTO notification.quarantine_admission
        (write_identity,quarantine_id,locator,write_attempt_id,fingerprint,byte_size,event_id,stable,key_id,format_version)
    VALUES (p_w,derived_id,'qobj/v1/' || p_w || '.bin',p_write_attempt,p_fingerprint,p_size,
            p_event_id,p_stable,p_key_id,p_format);
END;
$$;

-- Fixture owner verifies the encrypted object before entering this transaction.
CREATE FUNCTION notification.finalize_ref(
    w text, fp text, n bigint, event text, fmt integer, kid text, binding jsonb, token uuid,
    object_ref text, observed timestamptz, retain timestamptz
) RETURNS void LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET lock_timeout = '5s' SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    id uuid;
    prefix bytea := decode(left(w,32),'hex');
BEGIN
    IF current_setting('transaction_isolation') <> 'read committed'
       OR current_setting('statement_timeout') = '0' THEN
        RAISE EXCEPTION 'unsupported isolation';
    END IF;
    -- F must start after R committed. Never certify our own uncommitted INSERT.
    IF pg_current_xact_id_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'finalize requires a fresh transaction';
    END IF;
    prefix := set_byte(prefix,6,(get_byte(prefix,6) & 15) | 128);
    prefix := set_byte(prefix,8,(get_byte(prefix,8) & 63) | 128);
    id := encode(prefix,'hex')::uuid;
    PERFORM pg_advisory_xact_lock(hashtextextended(id::text,0));
    PERFORM 1 FROM notification.quarantine_admission a
      WHERE a.quarantine_id = id AND a.write_identity = w AND a.state = 'RESERVED'
        AND a.locator = object_ref AND a.write_attempt_id = token AND a.stable = binding
        AND a.event_id IS NOT DISTINCT FROM event AND a.key_id = kid AND a.format_version = fmt
        AND a.fingerprint = fp AND a.byte_size = n FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'finalize conflict'; END IF;
    INSERT INTO notification.notification_quarantine
        (quarantine_id,event_id,reason,raw_body_ref,fingerprint,byte_size,amqp_metadata,
         observed_at,recorded_at,retain_until)
    VALUES (id,event,'OVERSIZED',object_ref,fp,n,
        jsonb_build_object('oversized_fixture_v1',jsonb_build_object(
            'write_identity',w,'format_version',fmt,'key_id',kid,'stable',binding,'write_attempt_id',token)),
        observed,clock_timestamp(),retain);
    IF NOT FOUND THEN RAISE EXCEPTION 'missing reference'; END IF;
    UPDATE notification.quarantine_admission SET state='COMMITTED', committed_at=clock_timestamp()
        WHERE quarantine_id=id AND state='RESERVED' AND write_attempt_id=token;
    IF NOT FOUND THEN RAISE EXCEPTION 'missing transition'; END IF;
END;
$$;

CREATE TRIGGER quarantine_guard BEFORE INSERT OR UPDATE OR DELETE ON notification.notification_quarantine
    FOR EACH ROW EXECUTE FUNCTION notification.guard_quarantine();
CREATE TRIGGER quarantine_truncate BEFORE TRUNCATE ON notification.notification_quarantine
    EXECUTE FUNCTION notification.guard_quarantine();
CREATE TRIGGER admission_guard BEFORE UPDATE OR DELETE ON notification.quarantine_admission
    FOR EACH ROW EXECUTE FUNCTION notification.guard_admission();
CREATE TRIGGER admission_truncate BEFORE TRUNCATE ON notification.quarantine_admission
    EXECUTE FUNCTION notification.guard_admission();
ALTER FUNCTION notification.guard_admission() OWNER TO notification_migrator;
REVOKE ALL ON FUNCTION notification.guard_admission() FROM PUBLIC;
ALTER FUNCTION notification.guard_quarantine() OWNER TO notification_migrator;
REVOKE ALL ON FUNCTION notification.guard_quarantine() FROM PUBLIC;
ALTER FUNCTION notification.has_fence(uuid) OWNER TO notification_fence_reader;
REVOKE ALL ON FUNCTION notification.has_fence(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notification.has_fence(uuid) TO notification_app;
ALTER FUNCTION notification.admit(text,text,bigint,text,integer,text,jsonb,uuid) OWNER TO notification_migrator;
REVOKE ALL ON FUNCTION notification.admit(text,text,bigint,text,integer,text,jsonb,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notification.admit(text,text,bigint,text,integer,text,jsonb,uuid) TO notification_app;
ALTER FUNCTION notification.finalize_ref(text,text,bigint,text,integer,text,jsonb,uuid,text,timestamptz,timestamptz) OWNER TO notification_ref_finalizer;
REVOKE ALL ON FUNCTION notification.finalize_ref(text,text,bigint,text,integer,text,jsonb,uuid,text,timestamptz,timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notification.finalize_ref(text,text,bigint,text,integer,text,jsonb,uuid,text,timestamptz,timestamptz) TO notification_app;
