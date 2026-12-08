CREATE TABLE notification.notification_tasks (
    task_id uuid PRIMARY KEY,
    inbox_id uuid NOT NULL REFERENCES notification.inbox_messages(inbox_id) ON DELETE RESTRICT,
    notification_id text NOT NULL UNIQUE,
    notification_type text NOT NULL CHECK (btrim(notification_type) <> '' AND position(':' IN notification_type) = 0),
    channel text NOT NULL CHECK (channel IN ('internal', 'mock')),
    payload_snapshot jsonb NOT NULL CHECK (jsonb_typeof(payload_snapshot) = 'object'),
    status text NOT NULL CHECK (status IN ('PENDING', 'SENDING', 'UNKNOWN', 'SENT', 'FAILED')),
    attempt_count integer NOT NULL CHECK (attempt_count >= 0),
    next_attempt_at timestamptz,
    started_at timestamptz,
    completed_at timestamptz,
    claim_token uuid,
    lease_until timestamptz,
    provider_reference text,
    result jsonb CHECK (jsonb_typeof(result) = 'object'),
    last_error text,
    UNIQUE (inbox_id, notification_type, channel),
    CHECK ((next_attempt_at IS NOT NULL) = (status IN ('PENDING', 'UNKNOWN'))),
    CHECK ((started_at IS NOT NULL) = (attempt_count > 0)),
    CHECK (status = 'PENDING' OR attempt_count > 0),
    CHECK ((completed_at IS NOT NULL) = (status IN ('SENT', 'FAILED'))),
    CHECK ((claim_token IS NOT NULL) = (status = 'SENDING')),
    CHECK ((lease_until IS NOT NULL) = (status = 'SENDING'))
);

CREATE INDEX notification_tasks_due_idx ON notification.notification_tasks (next_attempt_at, task_id)
    WHERE status IN ('PENDING', 'UNKNOWN');
CREATE INDEX notification_tasks_lease_idx ON notification.notification_tasks (lease_until, task_id)
    WHERE status = 'SENDING';

CREATE TABLE notification.notification_attempts (
    task_id uuid NOT NULL REFERENCES notification.notification_tasks(task_id) ON DELETE RESTRICT,
    sequence_no integer NOT NULL CHECK (sequence_no > 0),
    started_at timestamptz NOT NULL,
    finished_at timestamptz,
    outcome text CHECK (outcome IN ('SENT', 'UNKNOWN', 'FAILED', 'RETRYABLE_FAILURE')),
    redacted_error text,
    PRIMARY KEY (task_id, sequence_no),
    CHECK ((finished_at IS NULL) = (outcome IS NULL)),
    CHECK (finished_at IS NULL OR finished_at >= started_at)
);

REVOKE ALL ON notification.notification_tasks, notification.notification_attempts FROM PUBLIC;
GRANT SELECT, INSERT ON notification.notification_tasks TO notification_app;
GRANT SELECT ON notification.notification_attempts TO notification_app;
