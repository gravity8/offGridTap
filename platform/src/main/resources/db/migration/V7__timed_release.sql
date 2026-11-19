-- Phase 3: timed release (phone lost or away).

-- When the platform last issued a freshness stamp for the batch. Offline use stops 48 h after
-- it; merchants sync (and upload) within 12 h after that. A blocked batch gets no more stamps,
-- so its timed release is due 60 h after this.
ALTER TABLE batches ADD COLUMN last_stamp_at TIMESTAMPTZ;
UPDATE batches SET last_stamp_at = issued_at;
ALTER TABLE batches ALTER COLUMN last_stamp_at SET NOT NULL;

-- When the customer asked for a timed release (from another device, through the partner).
ALTER TABLE batches ADD COLUMN release_requested_at TIMESTAMPTZ;
-- When the timed release ran: the remainder of the hold was queued for release.
ALTER TABLE batches ADD COLUMN timed_release_at TIMESTAMPTZ;

-- A first-history claim that arrived after the timed release is paid from the loss reserve,
-- and the customer owes it: the hold that should have paid it was already released. Recorded
-- here when the claim is made; posted to the ledger when the reserve capture is confirmed.
-- Collection is the partner's business (out of scope for Phase 3).
CREATE TABLE customer_receivables (
    batch_id      BYTEA NOT NULL,
    entry_no      INT NOT NULL,
    history       SMALLINT NOT NULL,
    customer_ref  BYTEA NOT NULL REFERENCES customers (customer_ref),
    amount        BIGINT NOT NULL CHECK (amount > 0),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (batch_id, entry_no, history),
    FOREIGN KEY (batch_id, entry_no, history) REFERENCES claims (batch_id, entry_no, history)
);
