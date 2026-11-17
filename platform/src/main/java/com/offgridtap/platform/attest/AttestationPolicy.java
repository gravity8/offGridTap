package com.offgridtap.platform.attest;

import java.util.Arrays;
import java.util.Locale;

/**
 * Decides whether an attested key qualifies, and for which tier. Pure: facts in, decision out.
 *
 * <p>Payment keys must be single-use and need the device PIN or a strong biometric on every use,
 * both hardware-enforced. Device keys (which sign API requests) only need to be hardware-backed
 * on a verified, locked device from the genuine app.
 */
public final class AttestationPolicy {

    public enum KeyKind { DEVICE, PAYMENT }

    public enum Tier { A, B }

    private final String appPackage;
    private final String appSigningCertSha256;

    public AttestationPolicy(String appPackage, String appSigningCertSha256) {
        this.appPackage = appPackage;
        this.appSigningCertSha256 = appSigningCertSha256.toLowerCase(Locale.ROOT);
    }

    /** The tier this key qualifies for; throws with a reason if it doesn't qualify. */
    public Tier decide(KeyFacts f, byte[] expectedChallenge, KeyKind kind) throws AttestationException {
        if (!Arrays.equals(f.challenge(), expectedChallenge)) {
            throw new AttestationException("challenge mismatch");
        }
        Tier tier;
        switch (f.securityLevel()) {
            case STRONG_BOX:
                tier = Tier.A;
                break;
            case TRUSTED_ENVIRONMENT:
                tier = Tier.B;
                break;
            default:
                throw new AttestationException("key not in secure hardware");
        }
        if (!f.originGenerated()) {
            throw new AttestationException("key imported, not generated in hardware");
        }
        if (!f.bootVerified() || !f.deviceLocked()) {
            throw new AttestationException("verified boot off or bootloader unlocked");
        }
        if (!f.packageNames().contains(appPackage)) {
            throw new AttestationException("key not created by the genuine app (package)");
        }
        if (!f.signingCertSha256s().contains(appSigningCertSha256)) {
            throw new AttestationException("key not created by the genuine app (signing certificate)");
        }
        if (kind == KeyKind.PAYMENT) {
            if (f.hardwareUsageCountLimit() == null || f.hardwareUsageCountLimit() != 1) {
                throw new AttestationException("usage limit of 1 not hardware-enforced");
            }
            if (f.hardwareNoAuthRequired()) {
                throw new AttestationException("key usable without user authentication");
            }
            Integer authType = f.hardwareUserAuthType();
            if (authType == null || (authType & (KeyFacts.AUTH_PASSWORD | KeyFacts.AUTH_BIOMETRIC)) == 0) {
                throw new AttestationException("device PIN or biometric not hardware-enforced");
            }
            Integer timeout = f.hardwareAuthTimeout();
            if (timeout != null && timeout != 0) {
                throw new AttestationException("authentication not required on every use");
            }
        }
        return tier;
    }
}
