package com.offgridtap.protocol.message;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.message.BatchCertificate.Model;
import com.offgridtap.protocol.message.BatchCertificate.Tier;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MessagesTest {

    private static final byte[] BATCH = id(1);
    private static final byte[] CUSTOMER = id(2);
    private static final byte[] MERCHANT = id(3);
    private static final byte[] POS = id(4);
    private static final byte[] REQUEST = id(5);
    private static final byte[] NONCE = id(6);
    private static final byte[] KEY_ID = {7, 7, 7, 7, 7, 7, 7, 7};
    private static final byte[] HOLD = "HOLD-0001".getBytes(StandardCharsets.US_ASCII);
    private static final long T0 = 1_795_000_000L;

    private static KeyPair issuer;
    private static List<KeyPair> batchKeys;

    @BeforeAll
    static void keys() throws Exception {
        issuer = newKeyPair();
        batchKeys = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            batchKeys.add(newKeyPair());
        }
    }

    @Test
    void modelCCertificateRoundTrips() throws Exception {
        Signed s = sign(issuer, certBody());
        BatchCertificate cert = BatchCertificate.decode(Signed.decode(s.encoded()));
        assertEquals(Model.C, cert.model());
        assertEquals(Tier.A, cert.tier());
        assertEquals(1_000_000L, cert.limit());
        assertEquals(3, cert.keyCount());
        assertEquals(batchKeys.get(1).getPublic(), cert.keys().get(1));
        assertArrayEquals(HOLD, cert.holdRef());
        assertNull(cert.balanceCheckedAt());
        assertArrayEquals(s.encoded(), cert.envelope().encoded());
    }

    // Model C is backed by a hold: a C certificate without hold_ref can't be settled.
    @Test
    void modelCRequiresHoldRef() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(certBody());
        m.remove(11L);
        assertThrows(InvalidMessageException.class, () -> BatchCertificate.decode(sign(issuer, enc(m))));
    }

    // Model-specific fields only appear for their model, so A and B can be added later without
    // a C certificate ever carrying ambiguous extras.
    @Test
    void modelCRejectsModelAField() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(certBody());
        m.put(12L, new CborValue.Uint(T0));
        assertThrows(InvalidMessageException.class, () -> BatchCertificate.decode(sign(issuer, enc(m))));
    }

    // Rule 5: every implementation must refuse an extra field, or two parties could disagree on
    // what a signed message says.
    @Test
    void extraFieldIsRejected() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(FreshnessStamp.body(BATCH, T0, KEY_ID));
        m.put(99L, new CborValue.Uint(1));
        assertThrows(InvalidMessageException.class, () -> FreshnessStamp.decode(sign(issuer, enc(m))));
    }

    @Test
    void missingFieldIsRejected() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(FreshnessStamp.body(BATCH, T0, KEY_ID));
        m.remove(3L);
        assertThrows(InvalidMessageException.class, () -> FreshnessStamp.decode(sign(issuer, enc(m))));
    }

    // Key 0 is the message type, so a signature made for one message can't pass as another.
    @Test
    void bodyOfOneTypeIsNotAcceptedAsAnother() throws Exception {
        Signed stamp = sign(issuer, FreshnessStamp.body(BATCH, T0, KEY_ID));
        assertThrows(InvalidMessageException.class, () -> BatchCertificate.decode(stamp));
        assertThrows(InvalidMessageException.class, () -> MerchantCredential.decode(stamp));
    }

    @Test
    void unsupportedVersionIsRejected() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(FreshnessStamp.body(BATCH, T0, KEY_ID));
        m.put(1L, new CborValue.Uint(2));
        assertThrows(InvalidMessageException.class, () -> FreshnessStamp.decode(sign(issuer, enc(m))));
    }

    @Test
    void payAndCloseEntriesRoundTrip() throws Exception {
        byte[] prev = new byte[32];
        Signed pay = sign(batchKeys.get(0), LogEntry.payBody(BATCH, 1, prev, 400_000, 400_000,
                new long[0], T0, MERCHANT, POS, REQUEST, NONCE));
        LogEntry p = LogEntry.decode(Signed.decode(pay.encoded()));
        assertEquals(LogEntry.Kind.PAY, p.kind());
        assertEquals(400_000, p.amount());
        assertArrayEquals(NONCE, p.nonce());

        Signed close = sign(batchKeys.get(1), LogEntry.closeBody(BATCH, 2, pay.hash(), 400_000,
                new long[] {1}, T0));
        LogEntry c = LogEntry.decode(close);
        assertEquals(LogEntry.Kind.CLOSE, c.kind());
        assertEquals(0, c.amount());
        assertArrayEquals(new long[] {1}, c.voidList());
        assertNull(c.merchantRef());
    }

    // A CLOSE names no merchant; one that does is malformed, not a payment.
    @Test
    void closeEntryWithMerchantFieldsIsRejected() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(LogEntry.closeBody(BATCH, 2, new byte[32], 0, new long[0], T0));
        m.put(10L, new CborValue.Bytes(MERCHANT));
        assertThrows(InvalidMessageException.class, () -> LogEntry.decode(sign(batchKeys.get(0), enc(m))));
    }

    @Test
    void payEntryWithoutNonceIsRejected() throws Exception {
        TreeMap<Long, CborValue> m = mapOf(LogEntry.payBody(BATCH, 1, new byte[32], 1, 1, new long[0], T0,
                MERCHANT, POS, REQUEST, NONCE));
        m.remove(13L);
        assertThrows(InvalidMessageException.class, () -> LogEntry.decode(sign(batchKeys.get(0), enc(m))));
    }

    // Customer phones carry no merchant block list; a short credential life is what bounds a
    // revoked merchant.
    @Test
    void credentialLongerThan30DaysIsRejected() throws Exception {
        ECPublicKey posKey = (ECPublicKey) newKeyPair().getPublic();
        byte[] name = "Mama Put".getBytes(StandardCharsets.UTF_8);
        long thirty = MerchantCredential.MAX_LIFETIME_SECONDS;
        MerchantCredential.decode(sign(issuer,
                MerchantCredential.body(MERCHANT, POS, posKey, name, T0, T0 + thirty, KEY_ID)));
        assertThrows(InvalidMessageException.class, () -> MerchantCredential.decode(sign(issuer,
                MerchantCredential.body(MERCHANT, POS, posKey, name, T0, T0 + thirty + 1, KEY_ID))));
    }

    @Test
    void requestWithOtherCurrencyOrZeroAmountIsRejected() throws Exception {
        TreeMap<Long, CborValue> usd = mapOf(PaymentRequest.body(MERCHANT, POS, REQUEST, 100, NONCE, T0));
        usd.put(6L, new CborValue.Uint(840));
        assertThrows(InvalidMessageException.class, () -> PaymentRequest.decode(sign(issuer, enc(usd))));
        assertThrows(InvalidMessageException.class, () -> PaymentRequest.decode(sign(issuer,
                PaymentRequest.body(MERCHANT, POS, REQUEST, 0, NONCE, T0))));
    }

    @Test
    void acceptanceRoundTrips() throws Exception {
        byte[] entryHash = P256.sha256(new byte[] {1});
        AcceptanceRecord a = AcceptanceRecord.decode(sign(issuer,
                AcceptanceRecord.body(entryHash, BATCH, 1, MERCHANT, POS, T0, 3)));
        assertArrayEquals(entryHash, a.entryHash());
        assertEquals(1, a.entryNo());
    }

    // The merchant must hash the exact envelope bytes the customer sent; carrying them as byte
    // strings means the bundle hands back those bytes untouched.
    @Test
    void bundlePreservesExactEnvelopeBytes() throws Exception {
        Signed cert = sign(issuer, certBody());
        Signed stamp = sign(issuer, FreshnessStamp.body(BATCH, T0, KEY_ID));
        Signed e1 = sign(batchKeys.get(0), LogEntry.payBody(BATCH, 1, cert.hash(), 5, 5, new long[0], T0,
                MERCHANT, POS, REQUEST, NONCE));
        PaymentBundle b = PaymentBundle.decode(PaymentBundle.encode(cert, stamp, Collections.singletonList(e1)));
        assertArrayEquals(cert.encoded(), b.certificate().encoded());
        assertArrayEquals(stamp.encoded(), b.stamp().encoded());
        assertArrayEquals(e1.hash(), b.entries().get(0).hash());

        Signed[] tap1 = PaymentBundle.decodeRequest(PaymentBundle.encodeRequest(cert, stamp));
        assertArrayEquals(cert.encoded(), tap1[0].encoded());
    }

    @Test
    void bundleWithEnvelopeNotCarriedAsBytesIsRejected() throws Exception {
        Signed stamp = sign(issuer, FreshnessStamp.body(BATCH, T0, KEY_ID));
        CborValue inline = Cbor.decode(stamp.encoded()); // the array itself, not wrapped in a bstr
        byte[] bad = Cbor.encode(new CborValue.Array(Arrays.asList(
                inline, new CborValue.Bytes(stamp.encoded()),
                new CborValue.Array(Collections.<CborValue>singletonList(new CborValue.Bytes(stamp.encoded()))))));
        assertThrows(InvalidMessageException.class, () -> PaymentBundle.decode(bad));
    }

    @Test
    void bodiesAreDeterministic() {
        assertArrayEquals(FreshnessStamp.body(BATCH, T0, KEY_ID), FreshnessStamp.body(BATCH, T0, KEY_ID));
        assertTrue(certBody().length > 0);
        assertArrayEquals(certBody(), certBody());
    }

    // ---- helpers ----

    private static byte[] certBody() {
        List<ECPublicKey> pubs = new ArrayList<>();
        for (KeyPair kp : batchKeys) {
            pubs.add((ECPublicKey) kp.getPublic());
        }
        return BatchCertificate.modelCBody(BATCH, CUSTOMER, Tier.A, 1_000_000L, pubs, T0,
                T0 + 7 * 86_400, KEY_ID, HOLD);
    }

    private static Signed sign(KeyPair kp, byte[] body) throws Exception {
        return Signed.of(body, P256.sign(kp.getPrivate(), body));
    }

    private static TreeMap<Long, CborValue> mapOf(byte[] body) throws Exception {
        return new TreeMap<>(((CborValue.Map) Cbor.decode(body)).entries());
    }

    private static byte[] enc(TreeMap<Long, CborValue> m) {
        return Cbor.encode(new CborValue.Map(m));
    }

    private static byte[] id(int fill) {
        byte[] b = new byte[16];
        Arrays.fill(b, (byte) fill);
        return b;
    }

    private static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }
}
