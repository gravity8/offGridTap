package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;

/** Acceptance record (message type 5), signed by the merchant's POS key. It is the claim. */
public final class AcceptanceRecord {

    public static final long TYPE = 5;

    private static final long ENTRY_HASH = 2;
    private static final long BATCH_ID = 3;
    private static final long ENTRY_NO = 4;
    private static final long MERCHANT_REF = 5;
    private static final long POS_ID = 6;
    private static final long ACCEPTED_AT = 7;
    private static final long SYNC_SEQ = 8;

    private final Signed envelope;
    private final byte[] entryHash;
    private final byte[] batchId;
    private final long entryNo;
    private final byte[] merchantRef;
    private final byte[] posId;
    private final long acceptedAt;
    private final long syncSeq;

    private AcceptanceRecord(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.entryHash = f.bytes(ENTRY_HASH, Fields.HASH_LENGTH);
        this.batchId = f.bytes(BATCH_ID, Fields.ID_LENGTH);
        this.entryNo = f.uint(ENTRY_NO);
        this.merchantRef = f.bytes(MERCHANT_REF, Fields.ID_LENGTH);
        this.posId = f.bytes(POS_ID, Fields.ID_LENGTH);
        this.acceptedAt = f.uint(ACCEPTED_AT);
        this.syncSeq = f.uint(SYNC_SEQ);
    }

    public static AcceptanceRecord decode(Signed envelope) throws InvalidMessageException {
        return new AcceptanceRecord(envelope, Fields.read("acceptance", envelope.bodyMap(), TYPE,
                ENTRY_HASH, BATCH_ID, ENTRY_NO, MERCHANT_REF, POS_ID, ACCEPTED_AT, SYNC_SEQ));
    }

    public static byte[] body(byte[] entryHash, byte[] batchId, long entryNo, byte[] merchantRef,
            byte[] posId, long acceptedAt, long syncSeq) {
        Fields.requireLength("entryHash", entryHash, Fields.HASH_LENGTH);
        Fields.requireLength("batchId", batchId, Fields.ID_LENGTH);
        Fields.requireLength("merchantRef", merchantRef, Fields.ID_LENGTH);
        Fields.requireLength("posId", posId, Fields.ID_LENGTH);
        return Cbor.encode(new Fields.Builder(TYPE)
                .bytes(ENTRY_HASH, entryHash)
                .bytes(BATCH_ID, batchId)
                .uint(ENTRY_NO, entryNo)
                .bytes(MERCHANT_REF, merchantRef)
                .bytes(POS_ID, posId)
                .uint(ACCEPTED_AT, acceptedAt)
                .uint(SYNC_SEQ, syncSeq)
                .build());
    }

    public Signed envelope() {
        return envelope;
    }

    public byte[] entryHash() {
        return Fields.copy(entryHash);
    }

    public byte[] batchId() {
        return Fields.copy(batchId);
    }

    public long entryNo() {
        return entryNo;
    }

    public byte[] merchantRef() {
        return Fields.copy(merchantRef);
    }

    public byte[] posId() {
        return Fields.copy(posId);
    }

    public long acceptedAt() {
        return acceptedAt;
    }

    /**
     * The merchant sync this acceptance was made under. The platform sums each POS's claims per
     * sync against the limit that sync carried.
     */
    public long syncSeq() {
        return syncSeq;
    }
}
