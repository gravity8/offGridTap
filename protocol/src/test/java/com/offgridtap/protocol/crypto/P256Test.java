package com.offgridtap.protocol.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class P256Test {

    private static final byte[] BODY = "entry 3 of batch 42".getBytes(StandardCharsets.US_ASCII);

    @Test
    void signProducesRawLowSSignatureThatVerifies() throws Exception {
        KeyPair kp = newKeyPair();
        for (int i = 0; i < 50; i++) { // random nonces: about half would be high-S unnormalized
            byte[] sig = P256.sign(kp.getPrivate(), BODY);
            assertEquals(64, sig.length);
            assertTrue(P256.isCanonical(sig));
            assertTrue(P256.verify((ECPublicKey) kp.getPublic(), BODY, sig));
        }
    }

    // The malleability attack: anyone can turn (r, s) into (r, n - s) without the key, giving a
    // second envelope with a different hash. Java's own verifier accepts the twin, which is why
    // we must reject it ourselves, or a merchant could claim one entry twice.
    @Test
    void highSTwinIsValidEcdsaButRejectedByOurVerify() throws Exception {
        KeyPair kp = newKeyPair();
        byte[] sig = P256.sign(kp.getPrivate(), BODY);
        byte[] twin = withS(sig, P256.N.subtract(sAsInt(sig)));

        Signature jdk = Signature.getInstance("SHA256withECDSA");
        jdk.initVerify(kp.getPublic());
        jdk.update(BODY);
        assertTrue(jdk.verify(P256.rawToDer(twin)), "twin is mathematically valid");

        assertFalse(P256.isCanonical(twin));
        assertFalse(P256.verify((ECPublicKey) kp.getPublic(), BODY, twin));
    }

    @Test
    void derFromKeystoreOrKmsIsNormalizedToLowS() throws Exception {
        KeyPair kp = newKeyPair();
        byte[] sig = P256.sign(kp.getPrivate(), BODY);
        byte[] highS = withS(sig, P256.N.subtract(sAsInt(sig)));
        assertArrayEquals(sig, P256.derToRawLowS(P256.rawToDer(highS)));
    }

    @Test
    void rejectsSignaturesOutsideTheValidRange() {
        byte[] zeroR = new byte[64];
        zeroR[63] = 1;
        assertFalse(P256.isCanonical(zeroR), "r = 0");

        byte[] zeroS = new byte[64];
        zeroS[31] = 1;
        assertFalse(P256.isCanonical(zeroS), "s = 0");

        byte[] rIsN = new byte[64];
        System.arraycopy(fixed(P256.N), 0, rIsN, 0, 32);
        rIsN[63] = 1;
        assertFalse(P256.isCanonical(rIsN), "r = n");

        assertFalse(P256.isCanonical(new byte[63]), "short");
        assertFalse(P256.isCanonical(new byte[72]), "DER-sized");
    }

    @Test
    void signatureOverDifferentBytesFails() throws Exception {
        KeyPair kp = newKeyPair();
        byte[] sig = P256.sign(kp.getPrivate(), BODY);
        byte[] tampered = BODY.clone();
        tampered[0] ^= 1;
        assertFalse(P256.verify((ECPublicKey) kp.getPublic(), tampered, sig));
        assertFalse(P256.verify((ECPublicKey) newKeyPair().getPublic(), BODY, sig), "other key");
    }

    @Test
    void publicKeyRoundTrips() throws Exception {
        ECPublicKey pub = (ECPublicKey) newKeyPair().getPublic();
        byte[] encoded = P256.encodePublicKey(pub);
        assertEquals(65, encoded.length);
        assertEquals(pub.getW(), P256.decodePublicKey(encoded).getW());
    }

    // A crafted point off the curve must never reach the verifier.
    @Test
    void rejectsPointsNotOnTheCurve() throws Exception {
        byte[] encoded = P256.encodePublicKey((ECPublicKey) newKeyPair().getPublic());
        byte[] offCurve = encoded.clone();
        offCurve[64] ^= 1;
        assertThrows(InvalidKeyException.class, () -> P256.decodePublicKey(offCurve));

        byte[] compressedPrefix = encoded.clone();
        compressedPrefix[0] = 0x02;
        assertThrows(InvalidKeyException.class, () -> P256.decodePublicKey(compressedPrefix));
        assertThrows(InvalidKeyException.class, () -> P256.decodePublicKey(Arrays.copyOf(encoded, 64)));
    }

    // ---- helpers ----

    static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private static BigInteger sAsInt(byte[] raw) {
        return new BigInteger(1, Arrays.copyOfRange(raw, 32, 64));
    }

    private static byte[] withS(byte[] raw, BigInteger s) {
        byte[] out = raw.clone();
        System.arraycopy(fixed(s), 0, out, 32, 32);
        return out;
    }

    private static byte[] fixed(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[32];
        int start = Math.max(0, b.length - 32);
        System.arraycopy(b, start, out, 32 - (b.length - start), b.length - start);
        return out;
    }
}
