package com.offgridtap.protocol.message;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class SignedTest {

    private static final BigInteger N = new BigInteger(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);

    private static final byte[] BODY = Cbor.encode(new CborValue.Map(
            Collections.<Long, CborValue>singletonMap(0L, new CborValue.Uint(4))));

    @Test
    void hashIsOverTheBytesAsReceived() throws Exception {
        KeyPair kp = newKeyPair();
        Signed s = Signed.of(BODY, P256.sign(kp.getPrivate(), BODY));
        Signed received = Signed.decode(s.encoded());
        assertArrayEquals(P256.sha256(s.encoded()), received.hash());
        assertArrayEquals(BODY, received.body());
        assertTrue(received.isSignedBy((ECPublicKey) kp.getPublic()));
    }

    // With low-S enforced at decode, the (r, n - s) twin can't even be parsed, so a merchant
    // can't manufacture a second envelope (with a second hash) for an entry it accepted.
    @Test
    void highSEnvelopeIsRejectedAtDecode() throws Exception {
        KeyPair kp = newKeyPair();
        byte[] sig = P256.sign(kp.getPrivate(), BODY);
        byte[] twin = sig.clone();
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(sig, 32, 64));
        byte[] highS = N.subtract(s).toByteArray();
        Arrays.fill(twin, 32, 64, (byte) 0);
        int start = Math.max(0, highS.length - 32);
        System.arraycopy(highS, start, twin, 64 - (highS.length - start), highS.length - start);

        byte[] envelope = Cbor.encode(new CborValue.Array(Arrays.<CborValue>asList(
                new CborValue.Bytes(BODY), new CborValue.Bytes(twin))));
        assertThrows(InvalidMessageException.class, () -> Signed.decode(envelope));
    }

    @Test
    void rejectsWrongEnvelopeShapes() {
        byte[] sig = new byte[64];
        sig[31] = 1;
        sig[63] = 1;
        assertThrows(InvalidMessageException.class, () -> Signed.decode(enc(
                new CborValue.Bytes(BODY), new CborValue.Bytes(sig), new CborValue.Uint(0))), "3 items");
        assertThrows(InvalidMessageException.class, () -> Signed.decode(enc(
                new CborValue.Bytes(BODY), new CborValue.Bytes(new byte[71]))), "DER-sized signature");
        assertThrows(InvalidMessageException.class, () -> Signed.decode(enc(
                new CborValue.Uint(1), new CborValue.Bytes(sig))), "body not bstr");
        assertThrows(InvalidMessageException.class, () -> Signed.decode(
                new byte[] {(byte) 0x9f, 0x40, 0x40, (byte) 0xff}), "indefinite array");
    }

    @Test
    void identicalBodiesAreTheSameEntry() throws Exception {
        KeyPair kp = newKeyPair();
        Signed a = Signed.of(BODY, P256.sign(kp.getPrivate(), BODY));
        Signed b = Signed.of(BODY, P256.sign(kp.getPrivate(), BODY)); // new random nonce
        assertFalse(Arrays.equals(a.encoded(), b.encoded()));
        assertTrue(a.sameBodyAs(b));
    }

    // One leaked key must not be usable for another job, and a revoked key must stop working.
    // Sandbox and production are separate lists, so neither trusts the other's keys.
    @Test
    void trustedKeysEnforcePurposeRevocationAndEnvironment() throws Exception {
        byte[] batchId = {1, 1, 1, 1, 1, 1, 1, 1};
        byte[] stampId = {2, 2, 2, 2, 2, 2, 2, 2};
        byte[] oldId = {3, 3, 3, 3, 3, 3, 3, 3};
        ECPublicKey batchKey = (ECPublicKey) newKeyPair().getPublic();
        ECPublicKey stampKey = (ECPublicKey) newKeyPair().getPublic();
        TrustedKeys production = TrustedKeys.builder()
                .add(batchId, batchKey, Purpose.BATCH)
                .add(stampId, stampKey, Purpose.STAMP)
                .addRevoked(oldId, (ECPublicKey) newKeyPair().getPublic(), Purpose.BATCH)
                .build();
        TrustedKeys sandbox = TrustedKeys.builder()
                .add(new byte[] {9, 9, 9, 9, 9, 9, 9, 9}, (ECPublicKey) newKeyPair().getPublic(), Purpose.BATCH)
                .build();

        assertNotNull(production.keyFor(batchId, Purpose.BATCH));
        assertNull(production.keyFor(batchId, Purpose.STAMP), "wrong purpose");
        assertNull(production.keyFor(stampId, Purpose.BATCH), "wrong purpose");
        assertNull(production.keyFor(oldId, Purpose.BATCH), "revoked");
        assertNull(production.keyFor(new byte[] {4, 4, 4, 4, 4, 4, 4, 4}, Purpose.BATCH), "unknown");
        assertNull(sandbox.keyFor(batchId, Purpose.BATCH), "production key unknown in sandbox");
    }

    private static byte[] enc(CborValue... items) {
        return Cbor.encode(new CborValue.Array(Arrays.asList(items)));
    }

    private static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }
}
