-- Snapshot evidence only. Neither outcome grants admission, object creation or ACK.
CREATE FUNCTION notification.probe_quarantine_reference(
    p_w text, p_fingerprint text, p_size bigint, p_event_id text,
    p_format integer, p_key_id text, p_stable jsonb, p_write_attempt uuid
) RETURNS smallint
LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $probe$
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
    field jsonb;
    kind text;
    val text;
    relation text;
    prefix bytea;
    derived_id uuid;
BEGIN
    -- Resolve UNKNOWN in a fresh transaction. A writer sees its own pending
    -- inserts (including subtransactions), so never certify from a writing transaction.
    IF pg_current_xact_id_if_assigned() IS NOT NULL THEN
        RETURN 0;
    END IF;

    IF (p_w COLLATE "C" ~ hex64 AND p_fingerprint COLLATE "C" ~ hex64
        AND p_size > 0 AND p_format = 2 AND p_write_attempt IS NOT NULL
        AND p_key_id COLLATE "C" ~ '^[A-Za-z0-9_-]{1,64}$'
        AND (p_event_id IS NULL OR p_event_id COLLATE "C" ~ wire)
        AND jsonb_typeof(p_stable) = 'object') IS NOT TRUE THEN
        RETURN 0;
    END IF;

    -- The fixture supplies the typed digest. JSONB serialization is not its preimage.
    IF (p_stable ?& keys AND p_stable - keys = '{}'::jsonb
        AND p_stable -> 'consumer' = '"notification.order-events.v1"'::jsonb
        AND jsonb_typeof(p_stable -> 'stable_property_digest') = 'string'
        AND (p_stable ->> 'stable_property_digest') COLLATE "C" ~ hex64
        AND p_stable -> 'body_event_id' = coalesce(to_jsonb(p_event_id), 'null'::jsonb)
        AND CASE WHEN p_event_id IS NULL THEN
            p_stable ->> 'body_event_status' IN ('MISSING','INVALID','DUPLICATE','MALFORMED','LIMIT_UNVERIFIED')
            ELSE p_stable ->> 'body_event_status' = 'UNIQUE' END) IS NOT TRUE THEN
        RETURN 0;
    END IF;

    FOREACH name IN ARRAY properties LOOP
        field := p_stable -> name;
        IF jsonb_typeof(field) <> 'object' THEN
            RETURN 0;
        END IF;
        IF (jsonb_typeof(field -> 'kind') = 'string' AND jsonb_typeof(field -> 'value') = 'string'
            AND field - 'kind' - 'value' = '{}'::jsonb) IS NOT TRUE THEN
            RETURN 0;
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
            RETURN 0;
        END IF;

        IF name = 'message_id' THEN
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
        RETURN 0;
    END IF;

    -- UUIDv8 is only a lookup key. Match the full W in both locator and metadata.
    prefix := decode(left(p_w, 32), 'hex');
    prefix := set_byte(prefix, 6, (get_byte(prefix, 6) & 15) | 128);
    prefix := set_byte(prefix, 8, (get_byte(prefix, 8) & 63) | 128);
    derived_id := encode(prefix, 'hex')::uuid;

    RETURN EXISTS (
        SELECT 1 FROM notification.notification_quarantine AS q
        WHERE q.quarantine_id = derived_id
          AND q.reason = 'OVERSIZED'
          AND q.raw_body_ref = 'qobj/v1/' || p_w || '.bin'
          AND q.encrypted_raw_body IS NULL
          AND q.fingerprint = p_fingerprint
          AND q.byte_size = p_size
          AND q.event_id IS NOT DISTINCT FROM p_event_id
          AND q.observed_hash IS NULL AND q.original_hash IS NULL
          AND q.amqp_metadata = jsonb_build_object('oversized_fixture_v1',
              jsonb_build_object('write_identity', p_w, 'format_version', p_format,
                  'key_id', p_key_id, 'stable', p_stable, 'write_attempt_id', p_write_attempt))
    )::integer::smallint;
END;
$probe$;

REVOKE ALL ON FUNCTION notification.probe_quarantine_reference(text,text,bigint,text,integer,text,jsonb,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notification.probe_quarantine_reference(text,text,bigint,text,integer,text,jsonb,uuid) TO notification_app;
