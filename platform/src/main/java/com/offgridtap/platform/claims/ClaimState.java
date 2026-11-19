package com.offgridtap.platform.claims;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Where a claim is on its way to the merchant. Capture and payout are separate steps: a bank can
 * capture and then fail to pay out (e.g. NIBSS to an invalid account), and a failed payout must
 * never look like a paid merchant. The same transitions are enforced in Postgres (V2 migration).
 */
public enum ClaimState {
    VALIDATED,
    REVIEW,
    REJECTED,
    CAPTURE_PENDING,
    CAPTURE_DEAD,
    CAPTURED,
    PAYOUT_PENDING,
    PAYOUT_FAILED,
    PAID;

    private static final Map<ClaimState, Set<ClaimState>> NEXT = Map.of(
            VALIDATED, EnumSet.of(CAPTURE_PENDING, REVIEW),
            REVIEW, EnumSet.of(VALIDATED, REJECTED),
            CAPTURE_PENDING, EnumSet.of(CAPTURED, CAPTURE_DEAD),
            CAPTURE_DEAD, EnumSet.of(CAPTURE_PENDING),
            CAPTURED, EnumSet.of(PAYOUT_PENDING),
            PAYOUT_PENDING, EnumSet.of(PAID, PAYOUT_FAILED),
            PAYOUT_FAILED, EnumSet.of(PAYOUT_PENDING),
            REJECTED, EnumSet.noneOf(ClaimState.class),
            PAID, EnumSet.noneOf(ClaimState.class));

    public boolean canMoveTo(ClaimState next) {
        return NEXT.get(this).contains(next);
    }
}
