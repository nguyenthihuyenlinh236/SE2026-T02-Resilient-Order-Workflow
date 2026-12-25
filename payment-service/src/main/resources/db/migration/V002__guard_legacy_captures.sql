CREATE TABLE payment_legacy_capture_guards (
    order_id VARCHAR(128) PRIMARY KEY REFERENCES captures(order_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    reason_code VARCHAR(64) NOT NULL CHECK (reason_code = 'LEGACY_CAPTURE_UNRECONCILED')
);

-- Flyway runs this migration in one transaction. Block Capture writes from the
-- start of the backfill until the trigger is installed and visible to writers.
LOCK TABLE captures IN SHARE ROW EXCLUSIVE MODE;

INSERT INTO payment_legacy_capture_guards (order_id, reason_code)
SELECT order_id, 'LEGACY_CAPTURE_UNRECONCILED' FROM captures;

CREATE FUNCTION record_legacy_capture_guard() RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    -- Resolve the guard in the same schema as captures regardless of the caller's search path.
    EXECUTE format('INSERT INTO %I.payment_legacy_capture_guards (order_id, reason_code) VALUES ($1, $2)',
        TG_TABLE_SCHEMA)
    USING NEW.order_id, 'LEGACY_CAPTURE_UNRECONCILED';
    RETURN NEW;
END;
$$;

CREATE TRIGGER captures_record_legacy_guard
AFTER INSERT ON captures
FOR EACH ROW EXECUTE FUNCTION record_legacy_capture_guard();
