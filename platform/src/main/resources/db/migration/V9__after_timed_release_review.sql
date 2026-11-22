-- A first-history claim paid from the reserve after a customer timed release is suspicious when
-- its acceptance was made under a sync the merchant pulled AFTER the batch was blocked: the
-- merchant already held the block list naming the batch and should have declined. Such a claim is
-- held for a person to confirm before the reserve pays. Allow the new review reason.
ALTER TABLE review_cases DROP CONSTRAINT review_cases_reason_check;
ALTER TABLE review_cases ADD CONSTRAINT review_cases_reason_check
    CHECK (reason IN ('VOIDED', 'LATE', 'REVOKED_POS', 'OVER_LIMIT', 'AFTER_TIMED_RELEASE'));
