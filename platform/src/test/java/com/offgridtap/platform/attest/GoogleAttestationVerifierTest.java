package com.offgridtap.platform.attest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.android.keyattestation.verifier.SecurityLevel;
import com.offgridtap.platform.attest.AttestationPolicy.KeyKind;
import com.offgridtap.protocol.crypto.P256;
import java.security.interfaces.ECPublicKey;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The real verifier (Google's chain validation and parsing + our policy) on chains built by
 * {@link TestChains}. Proves the facts the policy relies on are read from the right place.
 */
class GoogleAttestationVerifierTest {

    private final TestChains chains;
    private final AttestationPolicy policy = new AttestationPolicy(TestChains.PACKAGE,
            HexFormat.of().formatHex(TestChains.SIGNING_CERT), Clock.systemUTC());

    GoogleAttestationVerifierTest() throws Exception {
        chains = new TestChains();
    }

    private GoogleAttestationVerifier verifier(Set<String> revoked) {
        return new GoogleAttestationVerifier(() -> Set.of(chains.anchor()), () -> revoked, Clock.systemUTC(), policy);
    }

    private AttestationVerifier.AttestedKey verify(TestChains.Spec spec) throws Exception {
        TestChains.Chain c = chains.chain(spec);
        return verifier(Set.of()).verify(c.der(), pub(c), spec.challenge, KeyKind.PAYMENT);
    }

    private static byte[] pub(TestChains.Chain c) {
        return P256.encodePublicKey((ECPublicKey) c.key().getPublic());
    }

    @Test
    void genuineStrongBoxPaymentKeyPassesAsTierA() throws Exception {
        assertEquals(AttestationPolicy.Tier.A, verify(new TestChains.Spec()).tier());
    }

    @Test
    void teeKeyPassesAsTierB() throws Exception {
        TestChains.Spec s = new TestChains.Spec();
        s.level = SecurityLevel.TRUSTED_ENVIRONMENT;
        assertEquals(AttestationPolicy.Tier.B, verify(s).tier());
    }

    // The usage limit only counts if the hardware enforces it; the software list is the OS's
    // claim, which a rooted phone controls.
    @Test
    void usageLimitOnlyInSoftwareListIsRefused() {
        TestChains.Spec s = new TestChains.Spec();
        s.hardwareUsageLimit = null;
        s.softwareUsageLimit = 1;
        assertThrows(AttestationException.class, () -> verify(s));
    }

    @Test
    void keyWithoutPerUseAuthIsRefused() {
        TestChains.Spec s = new TestChains.Spec();
        s.noAuthRequired = true;
        s.authType = null;
        assertThrows(AttestationException.class, () -> verify(s));
    }

    @Test
    void unlockedBootloaderIsRefused() {
        TestChains.Spec s = new TestChains.Spec();
        s.locked = false;
        assertThrows(AttestationException.class, () -> verify(s));
    }

    @Test
    void otherAppIsRefused() {
        TestChains.Spec s = new TestChains.Spec();
        s.packageName = "com.evil.clone";
        assertThrows(AttestationException.class, () -> verify(s));
    }

    // Below Android 12 the single-use count isn't hardware-enforced; read from the hardware list.
    @Test
    void osOlderThanAndroid12IsRefused() {
        TestChains.Spec s = new TestChains.Spec();
        s.osVersion = 110000; // Android 11
        assertThrows(AttestationException.class, () -> verify(s));
    }

    // A device left on a stale security patch has known unpatched hardware/TEE exploits.
    @Test
    void stalePatchLevelIsRefused() {
        TestChains.Spec s = new TestChains.Spec();
        s.osPatchLevel = java.time.YearMonth.now().minusMonths(AttestationPolicy.MAX_PATCH_AGE_MONTHS + 1);
        assertThrows(AttestationException.class, () -> verify(s));
    }

    @Test
    void chainFromAnUntrustedRootIsRefused() throws Exception {
        TestChains other = new TestChains();
        TestChains.Chain c = other.chain(new TestChains.Spec());
        assertThrows(AttestationException.class,
                () -> verifier(Set.of()).verify(c.der(), pub(c), new TestChains.Spec().challenge, KeyKind.PAYMENT));
    }

    // A leaked attestation key is revoked by Google; chains through it must stop working.
    @Test
    void revokedIntermediateIsRefused() throws Exception {
        TestChains.Chain c = chains.chain(new TestChains.Spec());
        String serial = chains.attestationCert.getSerialNumber().toString(16);
        assertThrows(AttestationException.class,
                () -> verifier(Set.of(serial)).verify(c.der(), pub(c), new TestChains.Spec().challenge, KeyKind.PAYMENT));
    }

    // A genuine chain can't vouch for some other key the phone sends alongside it.
    @Test
    void claimedKeyMustBeTheAttestedKey() throws Exception {
        TestChains.Chain c = chains.chain(new TestChains.Spec());
        TestChains.Chain other = chains.chain(new TestChains.Spec());
        assertThrows(AttestationException.class,
                () -> verifier(Set.of()).verify(c.der(), pub(other), new TestChains.Spec().challenge, KeyKind.PAYMENT));
    }

    @Test
    void challengeFromAnotherRequestIsRefused() throws Exception {
        TestChains.Chain c = chains.chain(new TestChains.Spec());
        assertThrows(AttestationException.class,
                () -> verifier(Set.of()).verify(c.der(), pub(c), new byte[] {9, 9}, KeyKind.PAYMENT));
    }

    @Test
    void shortOrGarbageChainIsRefused() {
        assertThrows(AttestationException.class,
                () -> verifier(Set.of()).verify(List.of(new byte[] {1}), new byte[65], new byte[] {1}, KeyKind.DEVICE));
    }
}
