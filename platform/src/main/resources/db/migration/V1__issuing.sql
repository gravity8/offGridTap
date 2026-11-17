-- Phase 2: issuing. Amounts in kobo; IDs as raw bytes.

CREATE TABLE customers (
    customer_ref         BYTEA PRIMARY KEY,
    partner_customer_id  TEXT NOT NULL UNIQUE,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE devices (
    device_id           BYTEA PRIMARY KEY,
    customer_ref        BYTEA NOT NULL REFERENCES customers (customer_ref),
    public_key          BYTEA NOT NULL,
    tier                CHAR(1) NOT NULL CHECK (tier IN ('A', 'B')),
    -- Where each verdict came from. Devices enrolled with a stub or the simulator bypass are
    -- found by these columns and must re-verify once the real checks exist.
    attestation_source  TEXT NOT NULL CHECK (attestation_source IN ('GOOGLE', 'SIMULATOR')),
    integrity_source    TEXT NOT NULL CHECK (integrity_source IN ('GOOGLE', 'STUB')),
    enrolled_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE nonces (
    nonce       BYTEA PRIMARY KEY,
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ
);

CREATE TABLE batches (
    batch_id      BYTEA PRIMARY KEY,
    customer_ref  BYTEA NOT NULL REFERENCES customers (customer_ref),
    device_id     BYTEA NOT NULL REFERENCES devices (device_id),
    limit_kobo    BIGINT NOT NULL CHECK (limit_kobo > 0),
    hold_ref      TEXT NOT NULL,
    status        TEXT NOT NULL CHECK (status IN ('OPEN', 'CLOSED')),
    certificate   BYTEA NOT NULL,
    issued_at     TIMESTAMPTZ NOT NULL,
    expires_at    TIMESTAMPTZ NOT NULL
);

-- One open batch per customer, enforced by the database, not just the code.
CREATE UNIQUE INDEX one_open_batch_per_customer ON batches (customer_ref) WHERE status = 'OPEN';

-- Idempotency for batch requests: a retry with the same request ID gets the same answer and
-- never places a second hold.
CREATE TABLE batch_requests (
    device_id   BYTEA NOT NULL REFERENCES devices (device_id),
    request_id  BYTEA NOT NULL,
    status      TEXT NOT NULL CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    response    BYTEA,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (device_id, request_id)
);
