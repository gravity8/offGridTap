package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.crypto.TrustedKeys;

/** Freshness stamp (message type 2). Signed by an OffGridTap stamp key. */
public final class FreshnessStamp {

    public static final long TYPE = 2;

    private static final long BATCH_ID = 2;
    private static final long STAMPED_AT = 3;
    private static final long ISSUER_KEY_ID = 4;

    private final Signed envelope;
    private final byte[] batchId;
    private final long stampedAt;
    private final byte[] issuerKeyId;

    private FreshnessStamp(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.batchId = f.bytes(BATCH_ID, Fields.ID_LENGTH);
        this.stampedAt = f.uint(STAMPED_AT);
        this.issuerKeyId = f.bytes(ISSUER_KEY_ID, TrustedKeys.KEY_ID_LENGTH);
    }

    public static FreshnessStamp decode(Signed envelope) throws InvalidMessageException {
        return new FreshnessStamp(envelope,
                Fields.read("stamp", envelope.bodyMap(), TYPE, BATCH_ID, STAMPED_AT, ISSUER_KEY_ID));
    }

    public static byte[] body(byte[] batchId, long stampedAt, byte[] issuerKeyId) {
        Fields.requireLength("batchId", batchId, Fields.ID_LENGTH);
        Fields.requireLength("issuerKeyId", issuerKeyId, TrustedKeys.KEY_ID_LENGTH);
        return Cbor.encode(new Fields.Builder(TYPE)
                .bytes(BATCH_ID, batchId)
                .uint(STAMPED_AT, stampedAt)
                .bytes(ISSUER_KEY_ID, issuerKeyId)
                .build());
    }

    public Signed envelope() {
        return envelope;
    }

    public byte[] batchId() {
        return Fields.copy(batchId);
    }

    public long stampedAt() {
        return stampedAt;
    }

    public byte[] issuerKeyId() {
        return Fields.copy(issuerKeyId);
    }
}
