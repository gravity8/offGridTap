-- Phase 3: CLOSE and hold releases.
--
-- A CLOSE reveals the final total T. Release L - T at once (room never used). The rest stays
-- held: accepted entries until captured; pending or voided entries until claimed or the claim
-- window ends. So after a CLOSE the remaining hold is T minus what has been captured.

ALTER TABLE batches ADD COLUMN closed_total BIGINT;
ALTER TABLE batches ADD COLUMN closed_at TIMESTAMPTZ;

-- Releases go through the same kind of queue as captures: idempotent at the bank by our ID,
-- status asked before any retry, posted to the ledger only once the bank confirms.
CREATE TABLE hold_releases (
    batch_id         BYTEA NOT NULL REFERENCES batches (batch_id),
    reason           TEXT NOT NULL CHECK (reason IN ('CLOSE', 'TIMED', 'WINDOW')),
    amount           BIGINT NOT NULL CHECK (amount > 0),
    state            TEXT NOT NULL CHECK (state IN ('PENDING', 'DONE', 'DEAD')),
    attempts         INT NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL,
    last_error       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- One release per batch per reason, ever.
    PRIMARY KEY (batch_id, reason)
);
CREATE INDEX hold_releases_due ON hold_releases (next_attempt_at) WHERE state = 'PENDING';
