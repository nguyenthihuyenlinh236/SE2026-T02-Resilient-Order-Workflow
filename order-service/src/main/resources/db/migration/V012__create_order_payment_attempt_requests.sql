ALTER TABLE payment_obligations
    ADD CONSTRAINT payment_obligations_order_identity UNIQUE (order_id, obligation_id);

CREATE TABLE order_payment_attempt_requests (
    owner_principal_id VARCHAR(128) NOT NULL,
    order_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(512) NOT NULL CHECK (idempotency_key COLLATE "C" ~ '^[!-~]+$'),
    obligation_id UUID NOT NULL,
    attempt_id UUID NOT NULL UNIQUE,
    request_hash CHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    hash_schema_version VARCHAR(32) NOT NULL CHECK (hash_schema_version = 'attempt-request-v1'),
    response_status SMALLINT NOT NULL CHECK (response_status = 202),
    response_payload JSONB NOT NULL CHECK (jsonb_typeof(response_payload) = 'object'),
    accepted_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (owner_principal_id, order_id, idempotency_key),
    FOREIGN KEY (order_id, owner_principal_id) REFERENCES orders(order_id, owner_principal_id),
    FOREIGN KEY (order_id, obligation_id) REFERENCES payment_obligations(order_id, obligation_id),
    FOREIGN KEY (obligation_id, attempt_id) REFERENCES payment_attempts(obligation_id, attempt_id)
);
