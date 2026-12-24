-- Refs #66 #56: exact canonical Capture journal binding.
-- Addresses focused review 8002503324.
-- Additive only; no historical backfill or checksum changes.

ALTER TABLE operation_journal
    ADD CONSTRAINT payment_demo_journal_identity_unique
    UNIQUE (
        journal_id, operation, intent_id,
        command_id, request_hash
    );

ALTER TABLE payment_demo_capture_admissions
    ADD CONSTRAINT payment_demo_admission_journal_fk
    FOREIGN KEY (
        journal_id, operation, intent_id,
        command_id, payload_hash
    )
    REFERENCES operation_journal (
        journal_id, operation, intent_id,
        command_id, request_hash
    )
    DEFERRABLE INITIALLY DEFERRED;
