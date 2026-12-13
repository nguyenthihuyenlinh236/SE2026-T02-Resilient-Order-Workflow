ALTER TABLE notification.notification_attempts ADD COLUMN retry_not_before timestamptz,
    ADD CONSTRAINT notification_retry_floor CHECK (retry_not_before > started_at);

GRANT UPDATE (status, attempt_count, next_attempt_at, started_at, completed_at,
              claim_token, lease_until, provider_reference, result, last_error)
ON notification.notification_tasks TO notification_app;
GRANT INSERT (task_id, sequence_no, started_at, retry_not_before),
      UPDATE (finished_at, outcome, redacted_error)
ON notification.notification_attempts TO notification_app;

CREATE TABLE notification.notification_provider_receipts (
    notification_id text PRIMARY KEY,
    snapshot_fingerprint char(64) NOT NULL CHECK (snapshot_fingerprint ~ '^[0-9a-f]{64}$'),
    receipt_id uuid NOT NULL UNIQUE,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
REVOKE ALL ON notification.notification_provider_receipts FROM PUBLIC;
GRANT SELECT, INSERT ON notification.notification_provider_receipts TO notification_app;
