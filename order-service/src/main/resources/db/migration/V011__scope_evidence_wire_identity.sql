-- Keep storage UUIDs and historical audit references unchanged. Rows without
-- an original envelope remain outside the wire identity namespace.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM verified_evidence
        WHERE payload ? '_envelope'
          AND (jsonb_typeof(payload -> '_envelope') IS DISTINCT FROM 'object'
            OR jsonb_typeof(payload -> '_envelope' -> 'evidenceId') IS DISTINCT FROM 'string'
            OR (payload -> '_envelope' ->> 'evidenceId') !~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'
            OR jsonb_typeof(payload -> '_envelope' -> 'sourceService') IS DISTINCT FROM 'string'
            OR (payload -> '_envelope' ->> 'sourceService') IS DISTINCT FROM source_service)
    ) THEN
        RAISE EXCEPTION 'Inconsistent stored Evidence envelope; reconcile history before V011';
    END IF;
END
$$;

-- PostgreSQL rejects any existing same-source duplicate rather than selecting
-- a winner. App rollback after B1 writes must retain the source-aware reader.
CREATE UNIQUE INDEX verified_evidence_source_wire_id_uq
ON verified_evidence (
    source_service COLLATE "C",
    ((payload -> '_envelope' ->> 'evidenceId') COLLATE "C")
)
WHERE jsonb_typeof(payload -> '_envelope' -> 'evidenceId') = 'string';
