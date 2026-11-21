package com.offgridtap.platform.attest;

import com.android.keyattestation.verifier.AttestationApplicationId;
import com.android.keyattestation.verifier.AttestationPackageInfo;
import com.android.keyattestation.verifier.AuthorizationList;
import com.android.keyattestation.verifier.KeyDescription;
import com.android.keyattestation.verifier.Origin;
import com.android.keyattestation.verifier.PatchLevel;
import com.android.keyattestation.verifier.RootOfTrust;
import com.android.keyattestation.verifier.SecurityLevel;
import com.android.keyattestation.verifier.VerifiedBootState;
import com.google.protobuf.ByteString;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Builds Android-style key attestation chains (root → intermediate → attestation key → leaf)
 * signed by a test root, with whatever key properties a test needs. Stands in for a phone's
 * secure hardware so every policy failure can be tested through the real verifier.
 */
final class TestChains {

    static final String PACKAGE = "com.offgridtap.demo";
    static final byte[] SIGNING_CERT = HexFormat.of().parseHex("ab".repeat(32));

    /** What the "hardware" says about the key. */
    static final class Spec {
        SecurityLevel level = SecurityLevel.STRONG_BOX;
        Integer hardwareUsageLimit = 1;
        Integer softwareUsageLimit = null;
        boolean noAuthRequired = false;
        Integer authType = 3; // password | biometric
        Integer authTimeout = 0;
        boolean locked = true;
        VerifiedBootState boot = VerifiedBootState.VERIFIED;
        String packageName = PACKAGE;
        byte[] challenge = {1, 2, 3, 4};
        Integer osVersion = 120000; // Android 12
        java.time.YearMonth osPatchLevel = java.time.YearMonth.now(); // recent patch
    }

    final KeyPair root = ec();
    final X509Certificate rootCert;
    final KeyPair intermediate = ec();
    final X509Certificate intermediateCert;
    final KeyPair attestation = ec();
    final X509Certificate attestationCert;

    TestChains() throws Exception {
        rootCert = cert("CN=Test Root", root, "CN=Test Root", root, true, null, 1);
        intermediateCert = cert("SERIALNUMBER=5e21f07a, CN=Test Intermediate", intermediate, "CN=Test Root", root,
                true, null, 2);
        attestationCert = cert("CN=Test Attestation Key", attestation, "SERIALNUMBER=5e21f07a, CN=Test Intermediate",
                intermediate, true, null, 3);
    }

    TrustAnchor anchor() {
        return new TrustAnchor(rootCert, null);
    }

    /** A chain for a fresh key; returns the key pair and the chain (leaf first). */
    Chain chain(Spec s) throws Exception {
        KeyPair leaf = ec();
        // noAuthRequired is an ASN.1 presence flag: present (true) or absent (null), never false.
        PatchLevel patch = s.osPatchLevel == null ? null : new PatchLevel(s.osPatchLevel, null);
        AuthorizationList hw = authList(s.hardwareUsageLimit, s.noAuthRequired ? Boolean.TRUE : null, s.authType,
                s.authTimeout,
                Origin.GENERATED, new RootOfTrust(ByteString.copyFrom(new byte[32]), s.locked, s.boot, null),
                big(s.osVersion), patch, null);
        AttestationApplicationId appId = new AttestationApplicationId(
                Set.of(new AttestationPackageInfo(s.packageName, BigInteger.ONE)),
                Set.of(ByteString.copyFrom(SIGNING_CERT)));
        AuthorizationList sw = authList(s.softwareUsageLimit, null, null, null, null, null, null, null, appId);
        KeyDescription d = new KeyDescription(BigInteger.valueOf(300), s.level, BigInteger.valueOf(300), s.level,
                ByteString.copyFrom(s.challenge), ByteString.EMPTY, sw, hw);
        X509Certificate leafCert = cert("CN=Android Keystore Key", leaf, "CN=Test Attestation Key", attestation, false,
                d.encodeToAsn1(), 4);
        List<byte[]> der = new ArrayList<>();
        for (X509Certificate c : List.of(leafCert, attestationCert, intermediateCert, rootCert)) {
            der.add(c.getEncoded());
        }
        return new Chain(leaf, der);
    }

    record Chain(KeyPair key, List<byte[]> der) {
    }

    // ---- helpers ----

    private static AuthorizationList authList(Integer usageLimit, Boolean noAuth, Integer authType, Integer authTimeout,
            Origin origin, RootOfTrust rot, BigInteger osVersion, PatchLevel osPatchLevel,
            AttestationApplicationId appId) {
        return new AuthorizationList(
                Set.of(BigInteger.valueOf(2)), BigInteger.valueOf(3), null, null, null, null, BigInteger.ONE, null,
                null, null,
                null, null, null, big(usageLimit), noAuth, big(authType), big(authTimeout), null, null, null,
                null, origin, null, rot, osVersion, osPatchLevel, appId, null, null, null,
                null, null, null, null, null, null, null, null, null, true);
    }

    private static BigInteger big(Integer v) {
        return v == null ? null : BigInteger.valueOf(v);
    }

    private static KeyPair ec() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static X509Certificate cert(String subject, KeyPair subjectKey, String issuer, KeyPair issuerKey, boolean ca,
            byte[] keyDescription, long serial) throws Exception {
        Date from = new Date(System.currentTimeMillis() - 86_400_000L);
        Date to = new Date(System.currentTimeMillis() + 3_650L * 86_400_000L);
        JcaX509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(new X500Name(issuer), BigInteger.valueOf(serial),
                from, to, new X500Name(subject), subjectKey.getPublic());
        if (ca) {
            b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
            b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign));
        }
        if (keyDescription != null) {
            b.addExtension(new ASN1ObjectIdentifier("1.3.6.1.4.1.11129.2.1.17"), false, keyDescription);
        }
        return new JcaX509CertificateConverter().getCertificate(
                b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(issuerKey.getPrivate())));
    }
}
