package com.offgridtap.protocol.crypto;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;

/**
 * ECDSA P-256 / SHA-256 in OffGridTap's wire form: raw 64-byte {@code r||s}, low-S only.
 *
 * <p>ECDSA is malleable: if {@code (r, s)} is valid, so is {@code (r, n - s)}, and anyone can
 * make that twin without the key. {@link #sign} always returns the low-S form and
 * {@link #verify} rejects the high-S form, so each signed body has exactly one valid envelope.
 * Uses only {@code java.security}, so the same code runs on the backend and on Android (where
 * the {@link PrivateKey} is a Keystore handle).
 */
public final class P256 {

    public static final int SIGNATURE_LENGTH = 64;
    public static final int PUBLIC_KEY_LENGTH = 65;

    private static final int COORDINATE_LENGTH = 32;

    /** Curve prime p and order n (SEC 2, secp256r1). */
    private static final BigInteger P = new BigInteger(
            "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16);
    private static final BigInteger A = P.subtract(BigInteger.valueOf(3));
    private static final BigInteger B = new BigInteger(
            "5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16);
    static final BigInteger N = new BigInteger(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);
    private static final BigInteger HALF_N = N.shiftRight(1);

    private static final ECParameterSpec PARAMS = loadParams();

    private P256() {
    }

    // ---- signatures ----

    /** Signs {@code body} and returns the raw, low-S signature. */
    public static byte[] sign(PrivateKey key, byte[] body) throws GeneralSecurityException {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(body);
        return derToRawLowS(signer.sign());
    }

    /**
     * True only if {@code raw} is a canonical (low-S, in-range) signature by {@code key} over
     * exactly {@code body}. Never throws for bad input; a malformed signature is just invalid.
     */
    public static boolean verify(ECPublicKey key, byte[] body, byte[] raw) {
        if (!isCanonical(raw)) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(body);
            return verifier.verify(rawToDer(raw));
        } catch (InvalidKeyException | SignatureException e) {
            return false;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA256withECDSA unavailable", e);
        }
    }

    /** 64 bytes, {@code 1 <= r, s <= n-1}, and {@code s <= n/2}. */
    public static boolean isCanonical(byte[] raw) {
        if (raw == null || raw.length != SIGNATURE_LENGTH) {
            return false;
        }
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(raw, 0, COORDINATE_LENGTH));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(raw, COORDINATE_LENGTH, SIGNATURE_LENGTH));
        return r.signum() > 0 && r.compareTo(N) < 0
                && s.signum() > 0 && s.compareTo(HALF_N) <= 0;
    }

    /** Converts a DER signature (what Keystore and KMS return) to raw {@code r||s}, low-S. */
    public static byte[] derToRawLowS(byte[] der) throws SignatureException {
        // SEQUENCE { INTEGER r, INTEGER s }. P-256 signatures are at most 72 bytes, so every
        // length is short-form.
        if (der.length < 8 || der[0] != 0x30 || (der[1] & 0xFF) != der.length - 2) {
            throw new SignatureException("not a DER ECDSA signature");
        }
        int pos = 2;
        BigInteger[] rs = new BigInteger[2];
        for (int i = 0; i < 2; i++) {
            if (pos + 2 > der.length || der[pos] != 0x02) {
                throw new SignatureException("not a DER ECDSA signature");
            }
            int len = der[pos + 1] & 0xFF;
            pos += 2;
            if (len == 0 || len > 33 || pos + len > der.length) {
                throw new SignatureException("bad DER integer length");
            }
            rs[i] = new BigInteger(1, Arrays.copyOfRange(der, pos, pos + len));
            pos += len;
        }
        if (pos != der.length) {
            throw new SignatureException("trailing bytes in DER signature");
        }
        BigInteger r = rs[0];
        BigInteger s = rs[1];
        if (r.signum() == 0 || r.compareTo(N) >= 0 || s.signum() == 0 || s.compareTo(N) >= 0) {
            throw new SignatureException("signature value out of range");
        }
        if (s.compareTo(HALF_N) > 0) {
            s = N.subtract(s);
        }
        byte[] raw = new byte[SIGNATURE_LENGTH];
        writeFixed(r, raw, 0);
        writeFixed(s, raw, COORDINATE_LENGTH);
        return raw;
    }

    /** Converts raw {@code r||s} to DER, for the {@code java.security} verify call. */
    static byte[] rawToDer(byte[] raw) {
        byte[] r = new BigInteger(1, Arrays.copyOfRange(raw, 0, COORDINATE_LENGTH)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(raw, COORDINATE_LENGTH, SIGNATURE_LENGTH)).toByteArray();
        byte[] der = new byte[6 + r.length + s.length];
        der[0] = 0x30;
        der[1] = (byte) (4 + r.length + s.length);
        der[2] = 0x02;
        der[3] = (byte) r.length;
        System.arraycopy(r, 0, der, 4, r.length);
        der[4 + r.length] = 0x02;
        der[5 + r.length] = (byte) s.length;
        System.arraycopy(s, 0, der, 6 + r.length, s.length);
        return der;
    }

    // ---- public keys ----

    /**
     * Decodes an uncompressed point {@code 0x04||X||Y}, rejecting anything not on P-256 so a
     * crafted key can never reach the verifier.
     */
    public static ECPublicKey decodePublicKey(byte[] encoded) throws InvalidKeyException {
        if (encoded == null || encoded.length != PUBLIC_KEY_LENGTH || encoded[0] != 0x04) {
            throw new InvalidKeyException("not an uncompressed P-256 point");
        }
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(encoded, 1, 1 + COORDINATE_LENGTH));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(encoded, 1 + COORDINATE_LENGTH, PUBLIC_KEY_LENGTH));
        if (x.compareTo(P) >= 0 || y.compareTo(P) >= 0) {
            throw new InvalidKeyException("coordinate out of range");
        }
        BigInteger lhs = y.multiply(y).mod(P);
        BigInteger rhs = x.pow(3).add(A.multiply(x)).add(B).mod(P);
        if (!lhs.equals(rhs)) {
            throw new InvalidKeyException("point not on P-256");
        }
        try {
            return (ECPublicKey) KeyFactory.getInstance("EC")
                    .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), PARAMS));
        } catch (GeneralSecurityException e) {
            throw new InvalidKeyException("cannot build P-256 key", e);
        }
    }

    /** Encodes a P-256 public key as {@code 0x04||X||Y}. */
    public static byte[] encodePublicKey(ECPublicKey key) {
        byte[] out = new byte[PUBLIC_KEY_LENGTH];
        out[0] = 0x04;
        writeFixed(key.getW().getAffineX(), out, 1);
        writeFixed(key.getW().getAffineY(), out, 1 + COORDINATE_LENGTH);
        return out;
    }

    // ---- hashing ----

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- helpers ----

    /** Writes {@code v} as exactly 32 big-endian bytes at {@code offset}. */
    private static void writeFixed(BigInteger v, byte[] out, int offset) {
        byte[] b = v.toByteArray();
        int start = b.length > COORDINATE_LENGTH ? b.length - COORDINATE_LENGTH : 0;
        int len = b.length - start;
        System.arraycopy(b, start, out, offset + COORDINATE_LENGTH - len, len);
    }

    private static ECParameterSpec loadParams() {
        try {
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            return params.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("P-256 unavailable", e);
        }
    }
}
