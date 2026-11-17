package com.offgridtap.platform.partner;

/**
 * Model C partner integration: the customer's bank or wallet holds the money. One implementation
 * per partner; Models A and B will get their own adapter interfaces when built.
 *
 * <p>OffGridTap only instructs. The partner holds every naira and makes every payment.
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

    /** Returns {@code amount} of the hold to the customer's available balance. */
    Hold release(String holdRef, long amount) throws PartnerRefused, PartnerUnavailable;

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
