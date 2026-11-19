-- Phase 3: claims engine.

-- Merchant POS registry. An acceptance record counts only if signed by a registered, unrevoked
-- POS key. Payout always goes to the registered settlement account, never one named in an upload.
CREATE TABLE merchants (
    merchant_ref        BYTEA NOT NULL,
    pos_id              BYTEA NOT NULL,
    pos_key             BYTEA NOT NULL,
    settlement_account  TEXT NOT NULL,
    revoked             BOOLEAN NOT NULL DEFAULT false,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (merchant_ref, pos_id)
);

-- Every entry seen in any upload, by (batch, position, body hash). History 1 is the first
-- lineage the platform saw for the batch; any other body at a position, and everything that
-- chains from it, belongs to a later history. Comparing at every position catches a conflict
-- even where nobody claimed the conflicting entry.
CREATE TABLE log_entries (
    batch_id       BYTEA NOT NULL REFERENCES batches (batch_id),
    entry_no       INT NOT NULL CHECK (entry_no >= 1),
    history        SMALLINT NOT NULL CHECK (history >= 1),
    body_hash      BYTEA NOT NULL,
    envelope       BYTEA NOT NULL,
    first_seen_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (batch_id, entry_no, history),
    UNIQUE (batch_id, entry_no, body_hash)
);

-- Two different bodies at one position: proof of broken hardware.
CREATE TABLE conflicts (
    batch_id          BYTEA NOT NULL REFERENCES batches (batch_id),
    entry_no          INT NOT NULL,
    first_body_hash   BYTEA NOT NULL,
    other_body_hash   BYTEA NOT NULL,
    detected_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (batch_id, entry_no, other_body_hash)
);

CREATE TABLE blocked_devices (
    device_id   BYTEA PRIMARY KEY REFERENCES devices (device_id),
    reason      TEXT NOT NULL,
    blocked_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE batches DROP CONSTRAINT batches_status_check;
ALTER TABLE batches ADD CONSTRAINT batches_status_check CHECK (status IN ('OPEN', 'CLOSED', 'BLOCKED'));
