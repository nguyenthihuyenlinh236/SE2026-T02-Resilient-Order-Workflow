ALTER TABLE inventory_journal_proof_history
    DROP CONSTRAINT inventory_journal_proof_history_operation_check,
    ADD CONSTRAINT inventory_journal_proof_history_operation_check
        CHECK (operation IN ('RESERVE', 'COMMIT', 'RELEASE'));
