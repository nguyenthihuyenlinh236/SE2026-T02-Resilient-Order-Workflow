-- Validate existing rows as well as new writes. Defer the circular references
-- so the ledger, result and successful Attempt pointer can commit together.
ALTER TABLE payment_attempts
    ADD COLUMN posted_attempt_id UUID GENERATED ALWAYS AS
        (CASE WHEN status = 'SUCCEEDED' THEN attempt_id END) STORED,
    ADD COLUMN posted_debit_direction VARCHAR(6) GENERATED ALWAYS AS ('DEBIT'::varchar(6)) STORED;

ALTER TABLE payment_attempts
    ADD CONSTRAINT payment_success_requires_debit_fk
        FOREIGN KEY (obligation_id, posted_attempt_id, posted_debit_direction)
        REFERENCES payment_ledger(obligation_id, attempt_id, direction)
        DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT payment_success_requires_pointer_fk
        FOREIGN KEY (obligation_id, posted_attempt_id)
        REFERENCES payment_obligations(obligation_id, successful_attempt_id)
        DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE refund_obligations
    ADD COLUMN posted_refund_id VARCHAR(128) GENERATED ALWAYS AS
        (CASE WHEN status = 'SUCCEEDED' THEN refund_id END) STORED;

ALTER TABLE refund_obligations
    ADD CONSTRAINT refund_success_requires_credit_fk
        FOREIGN KEY (posted_refund_id) REFERENCES payment_ledger(refund_id)
        DEFERRABLE INITIALLY DEFERRED;

CREATE TRIGGER payment_successful_attempt_pointer_immutable
BEFORE UPDATE ON payment_obligations
FOR EACH ROW WHEN (OLD.successful_attempt_id IS NOT NULL
    AND OLD.successful_attempt_id IS DISTINCT FROM NEW.successful_attempt_id)
EXECUTE FUNCTION reject_payment_history_change();
