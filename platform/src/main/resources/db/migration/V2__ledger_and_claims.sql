-- Phase 3: double-entry ledger and claim state machine.
--
-- Ledger rules, enforced here so no code path can break them:
--   * append-only: no UPDATE, DELETE or TRUNCATE on the journal; corrections are new reversing
--     transactions;
--   * every transaction balances: its lines sum to zero (integer kobo), checked when the database
--     transaction commits;
--   * only what the bank confirmed is posted; requests in flight live in job tables, not here.
--
-- Sign convention: each transaction moves money between accounts. A positive amount is a debit
-- (money attributed to that account), a negative amount a credit (money attributed away from it).

CREATE TABLE ledger_accounts (
    account_id  BIGSERIAL PRIMARY KEY,
    kind        TEXT NOT NULL CHECK (kind IN
                    ('CUSTOMER_HOLD', 'PARTNER_SETTLEMENT', 'MERCHANT_PAYABLE', 'LOSS_RESERVE',
                     'CUSTOMER_RECEIVABLE')),
    ref         TEXT NOT NULL,
    UNIQUE (kind, ref)
);

CREATE TABLE ledger_transactions (
    transaction_id  BIGSERIAL PRIMARY KEY,
    kind            TEXT NOT NULL,
    -- Idempotency: one posting per business event (e.g. capture:<batch>:<entry>), so a retried
    -- confirmation can never be posted twice.
    reference       TEXT NOT NULL UNIQUE,
    posted_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ledger_lines (
    line_id         BIGSERIAL PRIMARY KEY,
    transaction_id  BIGINT NOT NULL REFERENCES ledger_transactions (transaction_id),
    account_id      BIGINT NOT NULL REFERENCES ledger_accounts (account_id),
    amount          BIGINT NOT NULL CHECK (amount <> 0)
);
CREATE INDEX ledger_lines_by_account ON ledger_lines (account_id);
CREATE INDEX ledger_lines_by_transaction ON ledger_lines (transaction_id);

-- Append-only.
CREATE FUNCTION ledger_forbid_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger is append-only: % on % is not allowed', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END $$;

CREATE TRIGGER ledger_lines_append_only BEFORE UPDATE OR DELETE ON ledger_lines
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_change();
CREATE TRIGGER ledger_lines_no_truncate BEFORE TRUNCATE ON ledger_lines
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_change();
CREATE TRIGGER ledger_transactions_append_only BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_change();
CREATE TRIGGER ledger_transactions_no_truncate BEFORE TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_change();

-- Every transaction balances, checked at commit (deferred), so a multi-line posting can be
-- written line by line but never committed unbalanced.
CREATE FUNCTION ledger_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    total BIGINT;
    lines INT;
BEGIN
    SELECT COALESCE(SUM(amount), 0), COUNT(*) INTO total, lines
        FROM ledger_lines WHERE transaction_id = NEW.transaction_id;
    IF total <> 0 OR lines < 2 THEN
        RAISE EXCEPTION 'ledger transaction % does not balance (sum %, % lines)',
            NEW.transaction_id, total, lines USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER ledger_lines_balanced AFTER INSERT ON ledger_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

-- A transaction header without lines is also unbalanced.
CREATE CONSTRAINT TRIGGER ledger_transactions_have_lines AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

-- ---------------------------------------------------------------------------
-- Claims: one per (batch, entry). The state machine is enforced here too.
--
--   VALIDATED -> CAPTURE_PENDING -> CAPTURED -> PAYOUT_PENDING -> PAID
--   VALIDATED -> REVIEW -> VALIDATED (approved) | REJECTED
--   CAPTURE_PENDING -> CAPTURE_DEAD (dead letter) -> CAPTURE_PENDING (manual retry)
--   PAYOUT_PENDING -> PAYOUT_FAILED -> PAYOUT_PENDING (retry)
--
-- A failed payout is its own state, so it can never look like a paid merchant.

CREATE TABLE claims (
    batch_id          BYTEA NOT NULL REFERENCES batches (batch_id),
    entry_no          INT NOT NULL CHECK (entry_no >= 1),
    amount            BIGINT NOT NULL CHECK (amount > 0),
    merchant_ref      BYTEA NOT NULL,
    pos_id            BYTEA NOT NULL,
    entry_body_hash   BYTEA NOT NULL,
    acceptance        BYTEA NOT NULL,
    -- Who funds it: the hold (first history seen) or the loss reserve (conflict, late claim).
    paid_from         TEXT NOT NULL CHECK (paid_from IN ('HOLD', 'RESERVE')),
    state             TEXT NOT NULL CHECK (state IN
                          ('VALIDATED', 'REVIEW', 'REJECTED', 'CAPTURE_PENDING', 'CAPTURE_DEAD',
                           'CAPTURED', 'PAYOUT_PENDING', 'PAYOUT_FAILED', 'PAID')),
    -- A conflicting history gets its own claim row for the same position.
    history           SMALLINT NOT NULL DEFAULT 1 CHECK (history >= 1),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (batch_id, entry_no, history)
);

CREATE TABLE claim_events (
    event_id    BIGSERIAL PRIMARY KEY,
    batch_id    BYTEA NOT NULL,
    entry_no    INT NOT NULL,
    history     SMALLINT NOT NULL,
    from_state  TEXT,
    to_state    TEXT NOT NULL,
    reason      TEXT,
    at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TRIGGER claim_events_append_only BEFORE UPDATE OR DELETE ON claim_events
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_change();

CREATE FUNCTION claims_check_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.state NOT IN ('VALIDATED', 'REVIEW') THEN
            RAISE EXCEPTION 'a claim starts as VALIDATED or REVIEW, not %', NEW.state
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    -- The money facts of a claim never change once recorded (checked before anything else, so
    -- an update that leaves the state alone can't slip through).
    IF NEW.amount <> OLD.amount OR NEW.entry_body_hash <> OLD.entry_body_hash
            OR NEW.merchant_ref <> OLD.merchant_ref OR NEW.paid_from <> OLD.paid_from
            OR NEW.batch_id <> OLD.batch_id OR NEW.entry_no <> OLD.entry_no OR NEW.history <> OLD.history
            OR NEW.acceptance <> OLD.acceptance OR NEW.pos_id <> OLD.pos_id THEN
        RAISE EXCEPTION 'claim amount, entry, merchant, acceptance and funding source are immutable'
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.state = NEW.state THEN
        RETURN NEW;
    END IF;
    IF NOT ((OLD.state, NEW.state) IN (
            ('VALIDATED', 'CAPTURE_PENDING'), ('VALIDATED', 'REVIEW'),
            ('REVIEW', 'VALIDATED'), ('REVIEW', 'REJECTED'),
            ('CAPTURE_PENDING', 'CAPTURED'), ('CAPTURE_PENDING', 'CAPTURE_DEAD'),
            ('CAPTURE_DEAD', 'CAPTURE_PENDING'),
            ('CAPTURED', 'PAYOUT_PENDING'),
            ('PAYOUT_PENDING', 'PAID'), ('PAYOUT_PENDING', 'PAYOUT_FAILED'),
            ('PAYOUT_FAILED', 'PAYOUT_PENDING'))) THEN
        RAISE EXCEPTION 'claim cannot move from % to %', OLD.state, NEW.state
            USING ERRCODE = 'check_violation';
    END IF;
    NEW.updated_at := now();
    RETURN NEW;
END $$;

CREATE TRIGGER claims_transition BEFORE INSERT OR UPDATE ON claims
    FOR EACH ROW EXECUTE FUNCTION claims_check_transition();
CREATE TRIGGER claims_no_delete BEFORE DELETE ON claims
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_change();
