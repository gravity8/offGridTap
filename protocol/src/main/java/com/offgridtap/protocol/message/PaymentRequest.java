package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;

/** Payment request (message type 3), tap 1, merchant to customer. Signed by the POS key. */
public final class PaymentRequest {

    public static final long TYPE = 3;
    public static final long CURRENCY_NGN = 566;

    private static final long MERCHANT_REF = 2;
    private static final long POS_ID = 3;
    private static final long REQUEST_ID = 4;
    private static final long AMOUNT = 5;
    private static final long CURRENCY = 6;
    private static final long NONCE = 7;
    private static final long CREATED_AT = 8;

    private final Signed envelope;
    private final byte[] merchantRef;
    private final byte[] posId;
    private final byte[] requestId;
    private final long amount;
    private final byte[] nonce;
    private final long createdAt;

    private PaymentRequest(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.merchantRef = f.bytes(MERCHANT_REF, Fields.ID_LENGTH);
        this.posId = f.bytes(POS_ID, Fields.ID_LENGTH);
        this.requestId = f.bytes(REQUEST_ID, Fields.ID_LENGTH);
        this.amount = f.uint(AMOUNT);
        if (f.uint(CURRENCY) != CURRENCY_NGN) {
            throw new InvalidMessageException("request: unsupported currency");
        }
        if (amount == 0) {
            throw new InvalidMessageException("request: amount must be above zero");
        }
        this.nonce = f.bytes(NONCE, Fields.ID_LENGTH);
        this.createdAt = f.uint(CREATED_AT);
    }

    public static PaymentRequest decode(Signed envelope) throws InvalidMessageException {
        return new PaymentRequest(envelope, Fields.read("request", envelope.bodyMap(), TYPE,
                MERCHANT_REF, POS_ID, REQUEST_ID, AMOUNT, CURRENCY, NONCE, CREATED_AT));
    }

    public static byte[] body(byte[] merchantRef, byte[] posId, byte[] requestId, long amount,
            byte[] nonce, long createdAt) {
        Fields.requireLength("merchantRef", merchantRef, Fields.ID_LENGTH);
        Fields.requireLength("posId", posId, Fields.ID_LENGTH);
        Fields.requireLength("requestId", requestId, Fields.ID_LENGTH);
        Fields.requireLength("nonce", nonce, Fields.ID_LENGTH);
        return Cbor.encode(new Fields.Builder(TYPE)
                .bytes(MERCHANT_REF, merchantRef)
                .bytes(POS_ID, posId)
                .bytes(REQUEST_ID, requestId)
                .uint(AMOUNT, amount)
                .uint(CURRENCY, CURRENCY_NGN)
                .bytes(NONCE, nonce)
                .uint(CREATED_AT, createdAt)
                .build());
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

    public byte[] requestId() {
        return Fields.copy(requestId);
    }

    /** In kobo, above zero. */
    public long amount() {
        return amount;
    }

    public byte[] nonce() {
        return Fields.copy(nonce);
    }

    public long createdAt() {
        return createdAt;
    }
}
