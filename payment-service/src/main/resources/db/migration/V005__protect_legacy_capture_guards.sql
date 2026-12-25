CREATE TRIGGER payment_legacy_capture_guards_immutable
BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_legacy_capture_guards
FOR EACH STATEMENT EXECUTE FUNCTION reject_payment_history_change();
