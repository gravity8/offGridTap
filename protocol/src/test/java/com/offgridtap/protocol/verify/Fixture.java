package com.offgridtap.protocol.verify;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.BatchCertificate;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.LogEntry;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A complete, valid Model C world: issuer keys, a 5-key batch with L = ₦10,000, a merchant POS,
 * and a ₦4,000 request. Tests break one thing at a time and check the exact decline reason.
 */
final class Fixture {

    static final long T0 = 1_795_000_000L;
    static final long NOW = T0 + 86_400;
    static final long LIMIT = 1_000_000;           // ₦10,000 in kobo
    static final long REQUEST_AMOUNT = 400_000;    // ₦4,000
    static final long EARLIER_AMOUNT = 100_000;    // ₦1,000 paid to another merchant earlier
    static final int N = 5;

    static final byte[] BATCH_KEY_ID = {1, 0, 0, 0, 0, 0, 0, 1};
    static final byte[] STAMP_KEY_ID = {2, 0, 0, 0, 0, 0, 0, 2};
    static final byte[] MERCHANT_KEY_ID = {3, 0, 0, 0, 0, 0, 0, 3};
    static final byte[] SYNC_KEY_ID = {4, 0, 0, 0, 0, 0, 0, 4};
    static final byte[] ROOT_KEY_ID = {0x0f, 0, 0, 0, 0, 0, 0, 0x0f};
    static final long SYNC_SEQ = 7;

    static final byte[] BATCH = id(0x10);
    static final byte[] CUSTOMER = id(0x11);
    static final byte[] MERCHANT = id(0x20);
    static final byte[] POS = id(0x21);
    static final byte[] REQUEST_ID = id(0x22);
    static final byte[] NONCE = id(0x23);
    static final byte[] OTHER_MERCHANT = id(0x30);
    static final byte[] OTHER_POS = id(0x31);

    final KeyPair batchIssuer;
    final KeyPair stampIssuer;
    final KeyPair merchantIssuer;
    final KeyPair pos;
    final List<KeyPair> customerKeys = new ArrayList<>();

    final TrustedKeys trusted;
    final Signed cert;
    final Signed stamp;
    final Signed credential;
    final Signed request;

    /** Fresh random keys. */
    Fixture() {
        this(randomKeys());
    }

    /** Given keys, in order: batch issuer, stamp issuer, merchant issuer, POS, customer keys 1..N. */
    Fixture(List<KeyPair> keys) {
        if (keys.size() != 4 + N) {
            throw new IllegalArgumentException("need " + (4 + N) + " keys");
        }
        batchIssuer = keys.get(0);
        stampIssuer = keys.get(1);
        merchantIssuer = keys.get(2);
        pos = keys.get(3);
        customerKeys.addAll(keys.subList(4, keys.size()));
        trusted = TrustedKeys.builder()
                .add(BATCH_KEY_ID, pub(batchIssuer), Purpose.BATCH)
                .add(STAMP_KEY_ID, pub(stampIssuer), Purpose.STAMP)
                .add(MERCHANT_KEY_ID, pub(merchantIssuer), Purpose.MERCHANT)
                .build();
        cert = certSignedBy(batchIssuer, BATCH_KEY_ID, BATCH);
        stamp = sign(stampIssuer, FreshnessStamp.body(BATCH, NOW - 3600, STAMP_KEY_ID));
        credential = sign(merchantIssuer, MerchantCredential.body(MERCHANT, POS, pub(pos),
                "Mama Put".getBytes(StandardCharsets.UTF_8), T0, T0 + MerchantCredential.MAX_LIFETIME_SECONDS,
                MERCHANT_KEY_ID));
        request = sign(pos, PaymentRequest.body(MERCHANT, POS, REQUEST_ID, REQUEST_AMOUNT, NONCE, NOW - 60));
    }

    Signed certSignedBy(KeyPair signer, byte[] keyId, byte[] batchId) {
        List<ECPublicKey> pubs = new ArrayList<>();
        for (KeyPair kp : customerKeys) {
            pubs.add(pub(kp));
        }
        return sign(signer, BatchCertificate.modelCBody(batchId, CUSTOMER, BatchCertificate.Tier.A, LIMIT,
                pubs, T0, T0 + 7 * 86_400, keyId, "HOLD-1".getBytes(StandardCharsets.US_ASCII)));
    }

    /** Entry 1: ₦1,000 to another merchant. Entry 2: ₦4,000 for this merchant's request. */
    List<Signed> validLog(Signed forCert) {
        Signed e1 = pay(1, forCert.hash(), EARLIER_AMOUNT, EARLIER_AMOUNT, new long[0],
                OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        Signed e2 = payForRequest(2, e1.hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0]);
        return Arrays.asList(e1, e2);
    }

    Signed pay(int no, byte[] prev, long amount, long total, long[] voids, byte[] merchant, byte[] posId,
            byte[] requestId, byte[] nonce) {
        return payWithBatch(no, BATCH, prev, amount, total, voids, merchant, posId, requestId, nonce);
    }

    Signed payWithBatch(int no, byte[] batch, byte[] prev, long amount, long total, long[] voids,
            byte[] merchant, byte[] posId, byte[] requestId, byte[] nonce) {
        return sign(customerKeys.get(no - 1), LogEntry.payBody(batch, no, prev, amount, total, voids, NOW,
                merchant, posId, requestId, nonce));
    }

    Signed payForRequest(int no, byte[] prev, long total, long[] voids) {
        return pay(no, prev, REQUEST_AMOUNT, total, voids, MERCHANT, POS, REQUEST_ID, NONCE);
    }

    Signed close(int no, byte[] prev, long total) {
        return sign(customerKeys.get(no - 1), LogEntry.closeBody(BATCH, no, prev, total, new long[0], NOW));
    }

    Signed acceptance(KeyPair signer, Signed entry, long entryNo) {
        return sign(signer, AcceptanceRecord.body(entry.hash(), BATCH, entryNo, MERCHANT, POS, NOW, SYNC_SEQ));
    }

    static byte[] bundle(Signed cert, Signed stamp, List<Signed> entries) {
        return PaymentBundle.encode(cert, stamp, entries);
    }

    byte[] validBundle() {
        return bundle(cert, stamp, validLog(cert));
    }

    /** Merchant context with this fixture's request open, synced 1 h ago, nothing accepted yet. */
    Ctx ctx() {
        return new Ctx();
    }

    final class Ctx {
        TrustedKeys keys = trusted;
        Long now = NOW;
        long lastSyncAt = NOW - 3600;
        boolean blocked = false;
        RequestState state = RequestState.open(decodedRequest());
        long acceptedSinceSync = 0;
        long offlineLimit = 5_000_000;

        MerchantContext build() {
            final RequestState s = state;
            return new MerchantContext(keys, MERCHANT, POS, now, lastSyncAt,
                    (customer, batch) -> blocked,
                    requestId -> s != null && Arrays.equals(requestId, REQUEST_ID) ? s : null,
                    acceptedSinceSync, offlineLimit);
        }
    }

    PaymentRequest decodedRequest() {
        try {
            return PaymentRequest.decode(request);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Signed sign(KeyPair kp, byte[] body) {
        try {
            return Signed.of(body, P256.sign(kp.getPrivate(), body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static ECPublicKey pub(KeyPair kp) {
        return (ECPublicKey) kp.getPublic();
    }

    static byte[] id(int fill) {
        byte[] b = new byte[16];
        Arrays.fill(b, (byte) fill);
        return b;
    }

    static List<KeyPair> randomKeys() {
        List<KeyPair> keys = new ArrayList<>();
        for (int i = 0; i < 4 + N; i++) {
            keys.add(newKeyPair());
        }
        return keys;
    }

    static KeyPair newKeyPair() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
