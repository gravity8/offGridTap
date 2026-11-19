package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.crypto.TrustedKeys;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.List;

/**
 * The platform's answer to a merchant sync (message type 10), signed by an OffGridTap sync key.
 * Everything the merchant phone decides offline rests on it: trusted time, the trusted-key list
 * (itself signed by the root), the block list and the offline limit.
 *
 * <p>The phone accepts an answer only if it echoes the nonce of the request it just sent and
 * carries a sync sequence higher than the last one it accepted (no replay, no rollback).
 */
public final class MerchantSync {

    public static final long TYPE = 10;

    private static final long MERCHANT_REF = 2;
    private static final long POS_ID = 3;
    private static final long NONCE = 4;
    private static final long SYNC_SEQ = 5;
    private static final long SERVER_TIME = 6;
    private static final long OFFLINE_LIMIT = 7;
    private static final long BLOCKED_CUSTOMERS = 8;
    private static final long BLOCKED_BATCHES = 9;
    private static final long KEY_LIST = 10;
    private static final long CREDENTIAL = 11;
    private static final long ISSUER_KEY_ID = 12;

    private static final int MAX_KEY_LIST = 16 * 1024;
    private static final int MAX_CREDENTIAL = 1024;

    private final Signed envelope;
    private final byte[] merchantRef;
    private final byte[] posId;
    private final byte[] nonce;
    private final long syncSeq;
    private final long serverTime;
    private final long offlineLimit;
    private final List<byte[]> blockedCustomers;
    private final List<byte[]> blockedBatches;
    private final KeyList keyList;
    private final Signed credential;

    private MerchantSync(Signed envelope, Fields f, KeyList keyList) throws InvalidMessageException {
        this.envelope = envelope;
        this.merchantRef = f.bytes(MERCHANT_REF, Fields.ID_LENGTH);
        this.posId = f.bytes(POS_ID, Fields.ID_LENGTH);
        this.nonce = f.bytes(NONCE, Fields.ID_LENGTH);
        this.syncSeq = f.uint(SYNC_SEQ);
        this.serverTime = f.uint(SERVER_TIME);
        this.offlineLimit = f.uint(OFFLINE_LIMIT);
        this.blockedCustomers = f.bytesArray(BLOCKED_CUSTOMERS, Fields.ID_LENGTH);
        this.blockedBatches = f.bytesArray(BLOCKED_BATCHES, Fields.ID_LENGTH);
        this.keyList = keyList;
        this.credential = f.has(CREDENTIAL) ? Signed.decode(f.bytes(CREDENTIAL, 1, MAX_CREDENTIAL)) : null;
    }

    /**
     * Decodes and checks the answer: the embedded key list must be signed by {@code root}, and the
     * answer by an unrevoked sync key from that list. The caller then checks the nonce, the
     * sequence and that the answer names this merchant and POS.
     */
    public static MerchantSync verify(Signed envelope, RootKey root) throws InvalidMessageException {
        Fields f = Fields.read("merchant sync", envelope.bodyMap(), TYPE, MERCHANT_REF, POS_ID, NONCE, SYNC_SEQ,
                SERVER_TIME, OFFLINE_LIMIT, BLOCKED_CUSTOMERS, BLOCKED_BATCHES, KEY_LIST, CREDENTIAL, ISSUER_KEY_ID);
        KeyList keyList = KeyList.verify(Signed.decode(f.bytes(KEY_LIST, 1, MAX_KEY_LIST)), root);
        ECPublicKey key = keyList.trustedKeys().keyFor(f.bytes(ISSUER_KEY_ID, TrustedKeys.KEY_ID_LENGTH),
                TrustedKeys.Purpose.SYNC);
        if (key == null || !envelope.isSignedBy(key)) {
            throw new InvalidMessageException("merchant sync: not signed by a trusted sync key");
        }
        return new MerchantSync(envelope, f, keyList);
    }

    /**
     * Canonical body bytes, ready for a sync key to sign. {@code credential} (a renewed merchant
     * credential envelope) may be null.
     */
    public static byte[] body(byte[] merchantRef, byte[] posId, byte[] nonce, long syncSeq, long serverTime,
            long offlineLimit, List<byte[]> blockedCustomers, List<byte[]> blockedBatches, byte[] keyList,
            byte[] credential, byte[] issuerKeyId) {
        Fields.requireLength("merchantRef", merchantRef, Fields.ID_LENGTH);
        Fields.requireLength("posId", posId, Fields.ID_LENGTH);
        Fields.requireLength("nonce", nonce, Fields.ID_LENGTH);
        Fields.requireLength("issuerKeyId", issuerKeyId, TrustedKeys.KEY_ID_LENGTH);
        for (byte[] id : blockedCustomers) {
            Fields.requireLength("blocked customer", id, Fields.ID_LENGTH);
        }
        for (byte[] id : blockedBatches) {
            Fields.requireLength("blocked batch", id, Fields.ID_LENGTH);
        }
        Fields.Builder b = new Fields.Builder(TYPE)
                .bytes(MERCHANT_REF, merchantRef)
                .bytes(POS_ID, posId)
                .bytes(NONCE, nonce)
                .uint(SYNC_SEQ, syncSeq)
                .uint(SERVER_TIME, serverTime)
                .uint(OFFLINE_LIMIT, offlineLimit)
                .bytesArray(BLOCKED_CUSTOMERS, blockedCustomers)
                .bytesArray(BLOCKED_BATCHES, blockedBatches)
                .bytes(KEY_LIST, keyList)
                .bytes(ISSUER_KEY_ID, issuerKeyId);
        if (credential != null) {
            b.bytes(CREDENTIAL, credential);
        }
        return Cbor.encode(b.build());
    }

    public Signed envelope() {
        return envelope;
    }

    public byte[] merchantRef() {
        return Fields.copy(merchantRef);
    }

    public byte[] posId() {
        return Fields.copy(posId);
    }

    public byte[] nonce() {
        return Fields.copy(nonce);
    }

    public long syncSeq() {
        return syncSeq;
    }

    public long serverTime() {
        return serverTime;
    }

    public long offlineLimit() {
        return offlineLimit;
    }

    public List<byte[]> blockedCustomers() {
        List<byte[]> out = new ArrayList<>();
        for (byte[] b : blockedCustomers) {
            out.add(b.clone());
        }
        return out;
    }

    public List<byte[]> blockedBatches() {
        List<byte[]> out = new ArrayList<>();
        for (byte[] b : blockedBatches) {
            out.add(b.clone());
        }
        return out;
    }

    public KeyList keyList() {
        return keyList;
    }

    /** A renewed merchant credential, or null. Verify it like any credential before use. */
    public Signed credential() {
        return credential;
    }
}
