package com.offgridtap.platform.attest;

import java.time.YearMonth;
import java.util.Set;

/**
 * What an attestation says about one key, extracted from a chain that already verified to a
 * trusted root. {@link AttestationPolicy} decides on these facts alone, so the policy is tested
 * without certificates and doesn't depend on the parsing library.
 *
 * <p>Only {@code hardwareEnforced} values count for the properties we rely on: a value in the
 * software-enforced list is just a claim by the OS, which a rooted phone can change.
 */
public record KeyFacts(
        SecurityLevel securityLevel,
        boolean originGenerated,
        boolean bootVerified,
        boolean deviceLocked,
        Integer hardwareUsageCountLimit,
        boolean hardwareNoAuthRequired,
        Integer hardwareUserAuthType,
        Integer hardwareAuthTimeout,
        byte[] challenge,
        Set<String> packageNames,
        Set<String> signingCertSha256s,
        /** Android OS version, encoded major*10000 + minor*100 + sub (Android 12 = 120000); null if absent. */
        Integer osVersion,
        /** The device's security patch level (year-month); null if absent. */
        YearMonth osPatchLevel) {

    public enum SecurityLevel { SOFTWARE, TRUSTED_ENVIRONMENT, STRONG_BOX }

    /** KeyMint user auth type bits. */
    public static final int AUTH_PASSWORD = 1;
    public static final int AUTH_BIOMETRIC = 2;
}
