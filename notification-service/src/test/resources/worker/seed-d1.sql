-- Synthetic Task Worker fixture. Load as notification_app in an isolated test database.
-- The worker tests can start from a due task, a second due task on a different channel,
-- and a future task without depending on Order Publisher or broker intake.
WITH fixture AS (
    SELECT statement_timestamp() AS now
)
INSERT INTO notification.inbox_messages (
    inbox_id, consumer_name, event_id, event_type, schema_version, payload_hash,
    envelope_dedupe_hash, received_at, processed_at, retain_until, disposition
)
SELECT
    '65000000-0000-4000-8000-000000000001',
    'notification.order-events.v1',
    '65000000-0000-4000-8000-000000000101',
    'OrderConfirmed',
    1,
    repeat('a', 64),
    repeat('b', 64),
    now,
    now,
    now + interval '1 day',
    'ACCEPTED'
FROM fixture;

INSERT INTO notification.notification_tasks (
    task_id, inbox_id, notification_id, notification_type, channel,
    payload_snapshot, status, attempt_count, next_attempt_at
)
SELECT task_id, inbox_id, 'notification:' || event_id || ':' || task_type || ':' || channel,
       task_type, channel, '{"orderId":"D1-TEST-ONLY","status":"CONFIRMED"}'::jsonb,
       'PENDING', 0, statement_timestamp() + due_offset
FROM notification.inbox_messages
CROSS JOIN (VALUES
    ('65000000-0000-4000-8000-000000000201'::uuid, 'OrderConfirmed', 'internal', interval '-2 seconds'),
    ('65000000-0000-4000-8000-000000000202'::uuid, 'OrderConfirmed', 'mock', interval '-1 second'),
    ('65000000-0000-4000-8000-000000000203'::uuid, 'FutureTest', 'mock', interval '1 day')
) AS tasks(task_id, task_type, channel, due_offset)
WHERE inbox_id = '65000000-0000-4000-8000-000000000001';
