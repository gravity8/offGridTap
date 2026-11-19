-- Phase 3: capture and payout queue, alerts.

-- When the batch's hold lapses at the partner. A capture still pending close to this is how an
-- outage turns into a real loss, so it raises an alert.
ALTER TABLE batches ADD COLUMN hold_expires_at TIMESTAMPTZ;

-- The queue. Workers take due jobs with FOR UPDATE SKIP LOCKED, so several workers never take
-- the same job, and nothing else (no broker) has to run.
CREATE TABLE settlement_jobs (
    job_id           BIGSERIAL PRIMARY KEY,
    kind             TEXT NOT NULL CHECK (kind IN ('CAPTURE', 'PAYOUT')),
    batch_id         BYTEA NOT NULL,
    entry_no         INT NOT NULL,
    history          SMALLINT NOT NULL,
    state            TEXT NOT NULL CHECK (state IN ('PENDING', 'DONE', 'DEAD')),
    attempts         INT NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- One capture job and one payout job per claim, ever.
    UNIQUE (kind, batch_id, entry_no, history),
    FOREIGN KEY (batch_id, entry_no, history) REFERENCES claims (batch_id, entry_no, history)
);
CREATE INDEX settlement_jobs_due ON settlement_jobs (next_attempt_at) WHERE state = 'PENDING';

-- Alerts are recorded and logged as codes; delivery (paging) is out of scope for Phase 3.
CREATE TABLE alerts (
    alert_id    BIGSERIAL PRIMARY KEY,
    code        TEXT NOT NULL,
    ref         TEXT NOT NULL,
    raised_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (code, ref)
);
