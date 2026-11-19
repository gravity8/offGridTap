package com.offgridtap.platform.settlement;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Capture and payout queue settings ({@code offgridtap.settlement.*}).
 *
 * @param workerEnabled run the scheduled worker (tests turn it off and drive it directly)
 * @param maxAttempts tries before a job goes to the dead letter state
 * @param baseBackoffSeconds first retry delay; doubles each attempt
 * @param maxBackoffSeconds retry delay cap
 * @param holdExpiryAlertSeconds alert when a capture is still pending this close to hold expiry
 * @param reserveHoldRef the standing hold on OffGridTap's loss-reserve account at the partner
 * @param voidAlertThreshold voided entries per customer in 30 days that raise VOID_RATE
 * @param reconcileGraceSeconds a hold this old with no batch behind it is an orphan and is released
 */
@ConfigurationProperties("offgridtap.settlement")
public record SettlementProperties(
        boolean workerEnabled,
        int maxAttempts,
        long baseBackoffSeconds,
        long maxBackoffSeconds,
        long holdExpiryAlertSeconds,
        String reserveHoldRef,
        int voidAlertThreshold,
        long reconcileGraceSeconds) {
}
