-- Flyway creates and owns the notification schema as notification_migrator.
REVOKE ALL ON SCHEMA notification FROM PUBLIC;
GRANT USAGE ON SCHEMA notification TO notification_app;

CREATE TABLE notification.inbox_messages (
    inbox_id uuid PRIMARY KEY,
    consumer_name varchar(128) NOT NULL,
    event_id varchar(128) NOT NULL,
    event_type text NOT NULL,
    schema_version integer NOT NULL CHECK (schema_version > 0),
    payload_hash char(64) NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    envelope_dedupe_hash char(64) NOT NULL CHECK (envelope_dedupe_hash ~ '^[0-9a-f]{64}$'),
    raw_ref text,
    received_at timestamptz NOT NULL,
    processed_at timestamptz NOT NULL,
    retain_until timestamptz NOT NULL,
    disposition varchar(16) NOT NULL CHECK (disposition IN ('ACCEPTED', 'IGNORED')),
    UNIQUE (consumer_name, event_id)
);

CREATE TABLE notification.notification_quarantine (
    quarantine_id uuid PRIMARY KEY,
    event_id varchar(128),
    observed_hash char(64) CHECK (observed_hash ~ '^[0-9a-f]{64}$'),
    original_hash char(64) CHECK (original_hash ~ '^[0-9a-f]{64}$'),
    reason text NOT NULL CHECK (btrim(reason) <> ''),
    raw_body_ref text CHECK (btrim(raw_body_ref) <> ''),
    encrypted_raw_body bytea CHECK (octet_length(encrypted_raw_body) > 0),
    fingerprint char(64) NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    byte_size bigint NOT NULL CHECK (byte_size >= 0),
    amqp_metadata jsonb NOT NULL CHECK (jsonb_typeof(amqp_metadata) = 'object'),
    observed_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL,
    retain_until timestamptz NOT NULL,
    CHECK (num_nonnulls(raw_body_ref, encrypted_raw_body) = 1)
);

REVOKE ALL ON notification.inbox_messages, notification.notification_quarantine FROM PUBLIC;
GRANT SELECT, INSERT ON notification.inbox_messages TO notification_app;
GRANT INSERT ON notification.notification_quarantine TO notification_app;
