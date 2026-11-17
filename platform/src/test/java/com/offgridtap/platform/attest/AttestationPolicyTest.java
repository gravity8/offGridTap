package com.offgridtap.platform.attest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.offgridtap.platform.attest.AttestationPolicy.KeyKind;
import com.offgridtap.platform.attest.AttestationPolicy.Tier;
import com.offgridtap.platform.attest.KeyFacts.SecurityLevel;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The whole offline design rests on payment keys that the hardware lets sign only once, and only
 * after the device PIN or a strong biometric. Each test removes one property and expects the key
 * to be refused, so a check that stops working fails its own test.
 */
class AttestationPolicyTest {

    private static final String PACKAGE = "com.offgridtap.demo";
    private static final String CERT = "ab".repeat(32);
    private static final byte[] CHALLENGE = {1, 2, 3, 4};

    private final AttestationPolicy policy = new AttestationPolicy(PACKAGE, CERT.toUpperCase());

    private static KeyFacts good() {
        return new KeyFacts(SecurityLevel.STRONG_BOX, true, true, true, 1, false,
                KeyFacts.AUTH_PASSWORD | KeyFacts.AUTH_BIOMETRIC, 0, CHALLENGE, Set.of(PACKAGE), Set.of(CERT));
    }

    private static KeyFacts with(UnaryOperator<Builder> change) {
        return change.apply(new Builder(good())).build();
    }

    @Test
    void strongBoxPaymentKeyIsTierA() throws Exception {
        assertEquals(Tier.A, policy.decide(good(), CHALLENGE, KeyKind.PAYMENT));
    }

    @Test
    void teePaymentKeyIsTierB() throws Exception {
        assertEquals(Tier.B, policy.decide(with(b -> b.level(SecurityLevel.TRUSTED_ENVIRONMENT)), CHALLENGE,
                KeyKind.PAYMENT));
    }

    @Test
    void softwareKeyIsRefused() {
        refused(with(b -> b.level(SecurityLevel.SOFTWARE)), KeyKind.PAYMENT);
        refused(with(b -> b.level(SecurityLevel.SOFTWARE)), KeyKind.DEVICE);
    }

    // A key created for an earlier request can't be replayed into a new one.
    @Test
    void challengeMustMatch() {
        assertThrows(AttestationException.class, () -> policy.decide(good(), new byte[] {9}, KeyKind.PAYMENT));
    }

    // Without the hardware usage limit, one key could sign two different entry j's.
    @Test
    void paymentKeyWithoutHardwareUsageLimitIsRefused() {
        refused(with(b -> b.usageLimit(null)), KeyKind.PAYMENT);
        refused(with(b -> b.usageLimit(2)), KeyKind.PAYMENT);
    }

    // A lost or stolen phone must not be able to pay.
    @Test
    void paymentKeyWithoutPerUseAuthIsRefused() {
        refused(with(b -> b.noAuthRequired(true)), KeyKind.PAYMENT);
        refused(with(b -> b.authType(null)), KeyKind.PAYMENT);
        refused(with(b -> b.authTimeout(30)), KeyKind.PAYMENT);
    }

    @Test
    void biometricOnlyOrPinOnlyIsAccepted() throws Exception {
        policy.decide(with(b -> b.authType(KeyFacts.AUTH_BIOMETRIC)), CHALLENGE, KeyKind.PAYMENT);
        policy.decide(with(b -> b.authType(KeyFacts.AUTH_PASSWORD)), CHALLENGE, KeyKind.PAYMENT);
    }

    @Test
    void unlockedOrUnverifiedDeviceIsRefused() {
        refused(with(b -> b.locked(false)), KeyKind.DEVICE);
        refused(with(b -> b.bootVerified(false)), KeyKind.DEVICE);
    }

    @Test
    void importedKeyIsRefused() {
        refused(with(b -> b.generated(false)), KeyKind.DEVICE);
    }

    // A repackaged app or another app on the phone can't get batches.
    @Test
    void otherAppIsRefused() {
        refused(with(b -> b.packages(Set.of("com.evil.clone"))), KeyKind.DEVICE);
        refused(with(b -> b.certs(Set.of("cd".repeat(32)))), KeyKind.DEVICE);
    }

    // The device key signs API requests many times; it needs hardware backing, not single use.
    @Test
    void deviceKeyNeedsNoUsageLimitOrPerUseAuth() throws Exception {
        assertEquals(Tier.A, policy.decide(with(b -> b.usageLimit(null).noAuthRequired(true).authType(null)),
                CHALLENGE, KeyKind.DEVICE));
    }

    private void refused(KeyFacts f, KeyKind kind) {
        assertThrows(AttestationException.class, () -> policy.decide(f, CHALLENGE, kind));
    }

    private static final class Builder {
        SecurityLevel level;
        boolean generated;
        boolean bootVerified;
        boolean locked;
        Integer usageLimit;
        boolean noAuthRequired;
        Integer authType;
        Integer authTimeout;
        Set<String> packages;
        Set<String> certs;

        Builder(KeyFacts f) {
            level = f.securityLevel();
            generated = f.originGenerated();
            bootVerified = f.bootVerified();
            locked = f.deviceLocked();
            usageLimit = f.hardwareUsageCountLimit();
            noAuthRequired = f.hardwareNoAuthRequired();
            authType = f.hardwareUserAuthType();
            authTimeout = f.hardwareAuthTimeout();
            packages = f.packageNames();
            certs = f.signingCertSha256s();
        }

        Builder level(SecurityLevel v) { level = v; return this; }
        Builder generated(boolean v) { generated = v; return this; }
        Builder bootVerified(boolean v) { bootVerified = v; return this; }
        Builder locked(boolean v) { locked = v; return this; }
        Builder usageLimit(Integer v) { usageLimit = v; return this; }
        Builder noAuthRequired(boolean v) { noAuthRequired = v; return this; }
        Builder authType(Integer v) { authType = v; return this; }
        Builder authTimeout(Integer v) { authTimeout = v; return this; }
        Builder packages(Set<String> v) { packages = v; return this; }
        Builder certs(Set<String> v) { certs = v; return this; }

        KeyFacts build() {
            return new KeyFacts(level, generated, bootVerified, locked, usageLimit, noAuthRequired, authType,
                    authTimeout, CHALLENGE, packages, certs);
        }
    }
}
