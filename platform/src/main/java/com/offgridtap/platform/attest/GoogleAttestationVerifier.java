package com.offgridtap.platform.attest;

import com.android.keyattestation.verifier.AttestationApplicationId;
import com.android.keyattestation.verifier.AttestationPackageInfo;
import com.android.keyattestation.verifier.AuthorizationList;
import com.android.keyattestation.verifier.ConstraintConfig;
import com.android.keyattestation.verifier.KeyDescription;
import com.android.keyattestation.verifier.Origin;
import com.android.keyattestation.verifier.RootOfTrust;
import com.android.keyattestation.verifier.VerificationResult;
import com.android.keyattestation.verifier.Verifier;
import com.android.keyattestation.verifier.VerifiedBootState;
import com.google.protobuf.ByteString;
import com.offgridtap.protocol.crypto.P256;
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Real Android key attestation. Google's {@code keyattestation} library verifies the chain to
 * Google's roots and checks revocation; we then extract the facts and apply
 * {@link AttestationPolicy}. The library sits only in this class, so replacing it touches
 * nothing else.
 */
public final class GoogleAttestationVerifier implements AttestationVerifier {

    private final Verifier verifier;
    private final AttestationPolicy policy;

    /**
     * @param trustAnchors Google's attestation roots in production; a test root in tests
     * @param revokedSerials Google's revocation list (hex serials), refreshed by the caller
     */
    public GoogleAttestationVerifier(Supplier<Set<TrustAnchor>> trustAnchors, Supplier<Set<String>> revokedSerials,
            Clock clock, AttestationPolicy policy) {
        this.verifier = new Verifier(trustAnchors::get, revokedSerials::get, clock::instant, null,
                new ConstraintConfig());
        this.policy = policy;
    }

    @Override
    public AttestedKey verify(List<byte[]> chain, byte[] publicKey, byte[] challenge, AttestationPolicy.KeyKind kind)
            throws AttestationException {
        List<X509Certificate> certs = parse(chain);
        VerificationResult result = verifier.verify(certs);
        if (!(result instanceof VerificationResult.Success)) {
            throw new AttestationException("chain rejected: " + result.getClass().getSimpleName());
        }
        VerificationResult.Success ok = (VerificationResult.Success) result;
        ECPublicKey leafKey = (ECPublicKey) ok.getPublicKey();
        if (!Arrays.equals(P256.encodePublicKey(leafKey), publicKey)) {
            throw new AttestationException("attested key differs from the key sent");
        }
        KeyDescription description;
        try {
            description = KeyDescription.parseFrom(certs.get(0));
        } catch (RuntimeException | com.android.keyattestation.verifier.ExtensionParsingException e) {
            throw new AttestationException("cannot read key description", e);
        }
        if (description == null) {
            throw new AttestationException("no key description");
        }
        AttestationPolicy.Tier tier = policy.decide(facts(description), challenge, kind);
        return new AttestedKey(leafKey, tier, source());
    }

    @Override
    public String source() {
        return "GOOGLE";
    }

    static KeyFacts facts(KeyDescription d) {
        AuthorizationList hw = d.getHardwareEnforced();
        RootOfTrust root = hw.getRootOfTrust();
        // The application ID is reported in the software-enforced list by design; it is still
        // signed by the attestation key, which the hardware controls.
        AttestationApplicationId appId = d.getSoftwareEnforced().getAttestationApplicationId();
        Set<String> packages = new HashSet<>();
        Set<String> signatures = new HashSet<>();
        if (appId != null) {
            for (AttestationPackageInfo p : appId.getPackages()) {
                packages.add(p.getName());
            }
            for (ByteString s : appId.getSignatures()) {
                signatures.add(HexFormat.of().formatHex(s.toByteArray()));
            }
        }
        return new KeyFacts(
                level(minLevel(d)),
                hw.getOrigin() == Origin.GENERATED,
                root != null && root.getVerifiedBootState() == VerifiedBootState.VERIFIED,
                root != null && root.getDeviceLocked(),
                toInt(hw.getUsageCountLimit()),
                Boolean.TRUE.equals(hw.getNoAuthRequired()),
                toInt(hw.getUserAuthType()),
                toInt(hw.getAuthTimeout()),
                d.getAttestationChallenge().toByteArray(),
                packages,
                signatures,
                toInt(hw.getOsVersion()),
                hw.getOsPatchLevel() == null ? null : hw.getOsPatchLevel().getYearMonth());
    }

    private static com.android.keyattestation.verifier.SecurityLevel minLevel(KeyDescription d) {
        return d.getAttestationSecurityLevel().compareTo(d.getKeyMintSecurityLevel()) <= 0
                ? d.getAttestationSecurityLevel() : d.getKeyMintSecurityLevel();
    }

    private static KeyFacts.SecurityLevel level(com.android.keyattestation.verifier.SecurityLevel l) {
        switch (l) {
            case STRONG_BOX:
                return KeyFacts.SecurityLevel.STRONG_BOX;
            case TRUSTED_ENVIRONMENT:
                return KeyFacts.SecurityLevel.TRUSTED_ENVIRONMENT;
            default:
                return KeyFacts.SecurityLevel.SOFTWARE;
        }
    }

    private static Integer toInt(BigInteger v) {
        if (v == null) {
            return null;
        }
        return v.bitLength() < 31 ? v.intValue() : Integer.MAX_VALUE;
    }

    private static List<X509Certificate> parse(List<byte[]> chain) throws AttestationException {
        if (chain == null || chain.size() < 3) {
            throw new AttestationException("attestation chain missing or too short");
        }
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            List<X509Certificate> out = new ArrayList<>();
            for (byte[] der : chain) {
                out.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
            }
            return out;
        } catch (CertificateException | ClassCastException e) {
            throw new AttestationException("unparseable certificate", e);
        }
    }
}
