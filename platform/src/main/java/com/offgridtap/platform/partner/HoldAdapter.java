package com.offgridtap.platform.partner;

/**
 * Model C partner integration: the customer's bank or wallet holds the money. One implementation
 * per partner; Models A and B will get their own adapter interfaces when built.
 *
 * <p>OffGridTap only instructs. The partner holds every naira and makes every payment.
 *
 * <p><b>Partial-capture contract:</b> {@link #capture} takes X and keeps the rest of the hold in
 * place. Some banks' lien APIs release the remainder on capture; that is the first question to
 * ask every real partner. A partner that can only capture once must be handled as
 * "once-at-close": the platform then asks the phone to CLOSE and re-arm at every sync, so
 * merchants don't wait for the customer to close. (Not built; no such partner yet.)
 *
 * <p><b>Capture and payout are separate</b>: a bank can capture and then fail to pay out (e.g.
 * NIBSS to an invalid account). Both are idempotent by our ID, and both have a status lookup,
 * so after a timeout we ask what happened before trying again.
 */
public interface HoldAdapter {

    enum Status { ACTIVE, RELEASED, EXPIRED }

    /** A hold as the partner reports it. Amounts in kobo; expiry in Unix seconds. */
    record Hold(String ref, long amount, long captured, long released, long expiresAt, Status status) {
        public long outstanding() {
            return amount - captured - released;
        }
    }

    /** Resolves the token the partner's own app got at login to the partner's customer ID. */
    String customerForToken(String token) throws PartnerRefused, PartnerUnavailable;

    /**
     * Places a hold of up to {@code amount} (less if the available balance is lower).
     * Repeating the same idempotency key returns the same hold, never a second one.
     */
    Hold place(String customerId, long amount, long expiresAt, String idempotencyKey)
            throws PartnerRefused, PartnerUnavailable;

    Hold check(String holdRef) throws PartnerRefused, PartnerUnavailable;

    /**
     * Every hold OffGridTap placed at this partner before {@code placedBefore} (Unix seconds),
     * for reconciliation: a hold with no batch behind it (issuing failed and the release that
     * should have followed was lost) is found here and released.
     */
    java.util.List<Hold> holdsPlacedBefore(long placedBefore) throws PartnerUnavailable;

    /** A release as the partner reports it. */
    record Release(String releaseId, String holdRef, long amount, String status) {
    }

    /**
     * Returns {@code amount} of the hold to the customer's available balance, once per
     * {@code releaseId}.
     */
    Release release(String holdRef, long amount, String releaseId) throws PartnerRefused, PartnerUnavailable;

    /** What happened to a release; empty if the partner never received it. */
    java.util.Optional<Release> releaseStatus(String releaseId) throws PartnerUnavailable;

    /** A capture as the partner reports it. */
    record Capture(String captureId, String holdRef, long amount, String status) {
    }

    /** A payout as the partner reports it: PAID or FAILED. */
    record Payout(String payoutId, long amount, String account, String status) {
        public boolean paid() {
            return "PAID".equals(status);
        }
    }

    /** Captures {@code amount} from the hold, leaving the rest held. Idempotent by {@code captureId}. */
    Capture capture(String holdRef, long amount, String captureId) throws PartnerRefused, PartnerUnavailable;

    /** What happened to a capture; empty if the partner never received it. */
    java.util.Optional<Capture> captureStatus(String captureId) throws PartnerUnavailable;

    /** Pays captured money to the merchant's registered account. Idempotent by {@code payoutId}. */
    Payout payout(String payoutId, long amount, String account) throws PartnerRefused, PartnerUnavailable;

    /** What happened to a payout; empty if the partner never received it. */
    java.util.Optional<Payout> payoutStatus(String payoutId) throws PartnerUnavailable;

    /** The partner said no (no balance, unknown customer, ...). */
    final class PartnerRefused extends Exception {
        public PartnerRefused(String message) {
            super(message);
        }
    }

    /** The partner couldn't be reached or failed. Safe to retry later. */
    final class PartnerUnavailable extends Exception {
        public PartnerUnavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
