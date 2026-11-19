-- Phase 3: claim window, voided entries, review cases.

-- Void lists from the first history: entry `voided_by` named `entry_no` as signed but never
-- accepted. A merchant claim for such an entry goes to review, unless the customer's own upload
-- holds a valid acceptance for it (then the void was false: pay and flag the customer).
CREATE TABLE voided_entries (
    batch_id    BYTEA NOT NULL REFERENCES batches (batch_id),
    entry_no    INT NOT NULL,
    voided_by   INT NOT NULL,
    seen_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (batch_id, entry_no)
);

-- Manual review: a claim in REVIEW has exactly one case. No UI yet; resolved via an admin call.
CREATE TABLE review_cases (
    case_id      BIGSERIAL PRIMARY KEY,
    batch_id     BYTEA NOT NULL,
    entry_no     INT NOT NULL,
    history      SMALLINT NOT NULL,
    reason       TEXT NOT NULL CHECK (reason IN ('VOIDED', 'LATE', 'REVOKED_POS')),
    state        TEXT NOT NULL CHECK (state IN ('OPEN', 'APPROVED', 'REJECTED')),
    opened_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at  TIMESTAMPTZ,
    UNIQUE (batch_id, entry_no, history),
    FOREIGN KEY (batch_id, entry_no, history) REFERENCES claims (batch_id, entry_no, history)
);

-- Customers whose own uploads contradict themselves (e.g. voiding an entry they hold an
-- acceptance for). Feeds fraud review; never shown to merchants.
CREATE TABLE customer_flags (
    customer_ref  BYTEA NOT NULL REFERENCES customers (customer_ref),
    code          TEXT NOT NULL,
    ref           TEXT NOT NULL,
    flagged_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (code, ref)
);

-- When the claim window was processed (unclaimed room released). The window ends 7 days after
-- the batch ends: its CLOSE, or its expiry, whichever came first.
ALTER TABLE batches ADD COLUMN window_closed_at TIMESTAMPTZ;
