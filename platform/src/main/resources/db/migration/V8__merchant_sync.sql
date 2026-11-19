-- Phase 4: merchant sync, block list, per-merchant offline limits.

-- The limit the POS gets at its next sync (kobo); set only by an admin call. The display name is
-- kept so a credential can be renewed at every sync.
ALTER TABLE merchants ADD COLUMN offline_limit BIGINT NOT NULL DEFAULT 5000000
    CHECK (offline_limit BETWEEN 2000000 AND 10000000);
ALTER TABLE merchants ADD COLUMN display_name BYTEA NOT NULL DEFAULT '\x4d65726368616e74';

-- Every sync answered: its sequence (per POS, strictly increasing), when, and the limit in force
-- for that window. Claims are summed per (merchant, POS, sequence) against that limit, never
-- the current setting, so lowering a limit can't flag an earlier window.
CREATE TABLE merchant_syncs (
    merchant_ref   BYTEA NOT NULL,
    pos_id         BYTEA NOT NULL,
    sync_seq       BIGINT NOT NULL CHECK (sync_seq > 0),
    synced_at      TIMESTAMPTZ NOT NULL,
    offline_limit  BIGINT NOT NULL,
    PRIMARY KEY (merchant_ref, pos_id, sync_seq),
    FOREIGN KEY (merchant_ref, pos_id) REFERENCES merchants (merchant_ref, pos_id)
);

-- Customers blocked by an admin: refused new batches and stamps, their open batches blocked,
-- named on the merchants' block list until their newest batch can no longer be used offline.
CREATE TABLE blocked_customers (
    customer_ref  BYTEA PRIMARY KEY REFERENCES customers (customer_ref),
    reason        TEXT NOT NULL,
    blocked_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Evidence against a merchant POS (e.g. a claim over its limit: an honest app can't exceed it).
-- Feeds the revocation review.
CREATE TABLE merchant_flags (
    merchant_ref  BYTEA NOT NULL,
    pos_id        BYTEA NOT NULL,
    code          TEXT NOT NULL,
    ref           TEXT NOT NULL,
    flagged_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (code, ref),
    FOREIGN KEY (merchant_ref, pos_id) REFERENCES merchants (merchant_ref, pos_id)
);

ALTER TABLE review_cases DROP CONSTRAINT review_cases_reason_check;
ALTER TABLE review_cases ADD CONSTRAINT review_cases_reason_check
    CHECK (reason IN ('VOIDED', 'LATE', 'REVOKED_POS', 'OVER_LIMIT'));

-- The sync window each claim's acceptance names; claims are summed per (merchant, POS, sequence).
ALTER TABLE claims ADD COLUMN sync_seq BIGINT;
CREATE INDEX claims_by_window ON claims (merchant_ref, pos_id, sync_seq);
