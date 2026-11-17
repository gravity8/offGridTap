package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;

/**
 * Log entry (message type 4), signed by key j from the certificate where j = entry number.
 *
 * <p>Decoding checks shape only. Whether numbering, hash links, totals and amounts are right is
 * the verifier's job, so each failure gets its own decline reason.
 */
public final class LogEntry {

    public static final long TYPE = 4;

    public enum Kind {
        PAY(1), CLOSE(2);

        final long code;

        Kind(long code) {
            this.code = code;
        }
    }

    private static final long BATCH_ID = 2;
    private static final long ENTRY_NO = 3;
    private static final long PREV_HASH = 4;
    private static final long ENTRY_TYPE = 5;
    private static final long AMOUNT = 6;
    private static final long RUNNING_TOTAL = 7;
    private static final long VOID_LIST = 8;
    private static final long TIME = 9;
    private static final long MERCHANT_REF = 10;
    private static final long POS_ID = 11;
    private static final long REQUEST_ID = 12;
    private static final long NONCE = 13;

    private final Signed envelope;
    private final byte[] batchId;
    private final long entryNo;
    private final byte[] prevHash;
    private final Kind kind;
    private final long amount;
    private final long runningTotal;
    private final long[] voidList;
    private final long time;
    private final byte[] merchantRef;
    private final byte[] posId;
    private final byte[] requestId;
    private final byte[] nonce;

    private LogEntry(Signed envelope, Fields f, Kind kind) throws InvalidMessageException {
        this.envelope = envelope;
        this.kind = kind;
        this.batchId = f.bytes(BATCH_ID, Fields.ID_LENGTH);
        this.entryNo = f.uint(ENTRY_NO);
        this.prevHash = f.bytes(PREV_HASH, Fields.HASH_LENGTH);
        this.amount = f.uint(AMOUNT);
        this.runningTotal = f.uint(RUNNING_TOTAL);
        this.voidList = f.uintArray(VOID_LIST);
        this.time = f.uint(TIME);
        boolean pay = kind == Kind.PAY;
        this.merchantRef = pay ? f.bytes(MERCHANT_REF, Fields.ID_LENGTH) : null;
        this.posId = pay ? f.bytes(POS_ID, Fields.ID_LENGTH) : null;
        this.requestId = pay ? f.bytes(REQUEST_ID, Fields.ID_LENGTH) : null;
        this.nonce = pay ? f.bytes(NONCE, Fields.ID_LENGTH) : null;
    }

    public static LogEntry decode(Signed envelope) throws InvalidMessageException {
        // Read the entry type first: PAY and CLOSE allow different fields.
        Fields probe = Fields.read("entry", envelope.bodyMap(), TYPE, BATCH_ID, ENTRY_NO, PREV_HASH,
                ENTRY_TYPE, AMOUNT, RUNNING_TOTAL, VOID_LIST, TIME, MERCHANT_REF, POS_ID, REQUEST_ID, NONCE);
        long type = probe.uint(ENTRY_TYPE);
        if (type == Kind.PAY.code) {
            return new LogEntry(envelope, probe, Kind.PAY);
        }
        if (type == Kind.CLOSE.code) {
            Fields f = Fields.read("close entry", envelope.bodyMap(), TYPE, BATCH_ID, ENTRY_NO, PREV_HASH,
                    ENTRY_TYPE, AMOUNT, RUNNING_TOTAL, VOID_LIST, TIME);
            return new LogEntry(envelope, f, Kind.CLOSE);
        }
        throw new InvalidMessageException("entry: unknown entry type " + type);
    }

    public static byte[] payBody(byte[] batchId, long entryNo, byte[] prevHash, long amount,
            long runningTotal, long[] voidList, long time, byte[] merchantRef, byte[] posId,
            byte[] requestId, byte[] nonce) {
        Fields.requireLength("merchantRef", merchantRef, Fields.ID_LENGTH);
        Fields.requireLength("posId", posId, Fields.ID_LENGTH);
        Fields.requireLength("requestId", requestId, Fields.ID_LENGTH);
        Fields.requireLength("nonce", nonce, Fields.ID_LENGTH);
        return Cbor.encode(common(batchId, entryNo, prevHash, Kind.PAY, amount, runningTotal, voidList, time)
                .bytes(MERCHANT_REF, merchantRef)
                .bytes(POS_ID, posId)
                .bytes(REQUEST_ID, requestId)
                .bytes(NONCE, nonce)
                .build());
    }

    public static byte[] closeBody(byte[] batchId, long entryNo, byte[] prevHash, long runningTotal,
            long[] voidList, long time) {
        return Cbor.encode(common(batchId, entryNo, prevHash, Kind.CLOSE, 0, runningTotal, voidList, time)
                .build());
    }

    private static Fields.Builder common(byte[] batchId, long entryNo, byte[] prevHash, Kind kind,
            long amount, long runningTotal, long[] voidList, long time) {
        Fields.requireLength("batchId", batchId, Fields.ID_LENGTH);
        Fields.requireLength("prevHash", prevHash, Fields.HASH_LENGTH);
        return new Fields.Builder(TYPE)
                .bytes(BATCH_ID, batchId)
                .uint(ENTRY_NO, entryNo)
                .bytes(PREV_HASH, prevHash)
                .uint(ENTRY_TYPE, kind.code)
                .uint(AMOUNT, amount)
                .uint(RUNNING_TOTAL, runningTotal)
                .uintArray(VOID_LIST, voidList)
                .uint(TIME, time);
    }

    public Signed envelope() {
        return envelope;
    }

    public byte[] batchId() {
        return Fields.copy(batchId);
    }

    public long entryNo() {
        return entryNo;
    }

    public byte[] prevHash() {
        return Fields.copy(prevHash);
    }

    public Kind kind() {
        return kind;
    }

    public long amount() {
        return amount;
    }

    public long runningTotal() {
        return runningTotal;
    }

    public long[] voidList() {
        return voidList.clone();
    }

    /** Phone wall-clock time: information only, never used for a decision. */
    public long time() {
        return time;
    }

    /** PAY only; null for CLOSE. */
    public byte[] merchantRef() {
        return Fields.copy(merchantRef);
    }

    /** PAY only; null for CLOSE. */
    public byte[] posId() {
        return Fields.copy(posId);
    }

    /** PAY only; null for CLOSE. */
    public byte[] requestId() {
        return Fields.copy(requestId);
    }

    /** PAY only; null for CLOSE. */
    public byte[] nonce() {
        return Fields.copy(nonce);
    }
}
