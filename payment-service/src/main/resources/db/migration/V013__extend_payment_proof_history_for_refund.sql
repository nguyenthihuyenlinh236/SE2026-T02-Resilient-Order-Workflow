-- Refs #31 #56: approved B2-F08.
-- Preserve existing CAPTURE history and shared proof version guards.
ALTER TABLE payment_journal_proof_history
    DROP CONSTRAINT payment_journal_proof_history_operation_check,
    ADD CONSTRAINT payment_journal_proof_history_operation_check
        CHECK (operation IN ('CAPTURE', 'REFUND'));
