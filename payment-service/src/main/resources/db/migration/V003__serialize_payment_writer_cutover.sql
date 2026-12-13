CREATE TABLE payment_write_mode (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    mode VARCHAR(16) NOT NULL CHECK (mode IN ('LEGACY', 'CANONICAL'))
);
INSERT INTO payment_write_mode (singleton, mode) VALUES (TRUE, 'LEGACY');

CREATE FUNCTION require_legacy_payment_writer() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    current_mode TEXT;
BEGIN
    -- TRUNCATE takes an exclusive table lock before reaching this trigger.
    -- Reject it without waiting for the mode row that cutover holds while reading captures.
    IF TG_OP = 'TRUNCATE' THEN
        RAISE EXCEPTION 'Legacy capture history cannot be truncated' USING ERRCODE = '23514';
    END IF;
    EXECUTE format('SELECT mode FROM %I.payment_write_mode WHERE singleton FOR SHARE', TG_TABLE_SCHEMA)
        INTO current_mode;
    IF current_mode IS DISTINCT FROM 'LEGACY' THEN
        RAISE EXCEPTION 'Legacy payment writes are disabled' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER captures_require_legacy_writer
BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON captures
FOR EACH STATEMENT EXECUTE FUNCTION require_legacy_payment_writer();

CREATE FUNCTION validate_payment_writer_cutover() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    missing_guard BOOLEAN;
BEGIN
    IF TG_OP <> 'UPDATE' THEN
        RAISE EXCEPTION 'Payment write mode cannot be removed' USING ERRCODE = '23514';
    END IF;
    IF OLD.mode <> 'LEGACY' OR NEW.mode <> 'CANONICAL' THEN
        RAISE EXCEPTION 'Only LEGACY to CANONICAL cutover is allowed' USING ERRCODE = '23514';
    END IF;
    EXECUTE format(
        'SELECT EXISTS (SELECT 1 FROM %1$I.captures c
            WHERE NOT EXISTS (SELECT 1 FROM %1$I.payment_legacy_capture_guards g WHERE g.order_id = c.order_id))',
        TG_TABLE_SCHEMA)
        INTO missing_guard;
    IF missing_guard THEN
        RAISE EXCEPTION 'Legacy Capture is missing its guard' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_write_mode_validate_cutover
BEFORE UPDATE OR DELETE ON payment_write_mode
FOR EACH ROW EXECUTE FUNCTION validate_payment_writer_cutover();

CREATE TRIGGER payment_write_mode_prevent_truncate
BEFORE TRUNCATE ON payment_write_mode
FOR EACH STATEMENT EXECUTE FUNCTION validate_payment_writer_cutover();
