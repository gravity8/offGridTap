package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import java.security.InvalidKeyException;
import java.security.interfaces.ECPublicKey;

/** Merchant credential (message type 6), one per POS. Signed by an OffGridTap merchant key. */
public final class MerchantCredential {

    public static final long TYPE = 6;

    /**
     * Customer phones carry no merchant block list, so credentials must expire quickly. Merchants
     * get a new one at sync, so a revoked merchant drops out of customer phones within this time.
     */
    public static final long MAX_LIFETIME_SECONDS = 72L * 60 * 60;

    private static final long MERCHANT_REF = 2;
    private static final long POS_ID = 3;
    private static final long POS_KEY = 4;
    private static final long DISPLAY_NAME = 5;
    private static final long ISSUED_AT = 6;
    private static final long EXPIRES_AT = 7;
    private static final long ISSUER_KEY_ID = 8;

    private final Signed envelope;
    private final byte[] merchantRef;
    private final byte[] posId;
    private final ECPublicKey posKey;
    private final byte[] displayName;
    private final long issuedAt;
    private final long expiresAt;
    private final byte[] issuerKeyId;

    private MerchantCredential(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.merchantRef = f.bytes(MERCHANT_REF, Fields.ID_LENGTH);
        this.posId = f.bytes(POS_ID, Fields.ID_LENGTH);
        try {
            this.posKey = P256.decodePublicKey(f.bytes(POS_KEY, P256.PUBLIC_KEY_LENGTH));
        } catch (InvalidKeyException e) {
            throw new InvalidMessageException("credential: invalid POS key", e);
        }
        this.displayName = f.bytes(DISPLAY_NAME, 1, 64);
        this.issuedAt = f.uint(ISSUED_AT);
        this.expiresAt = f.uint(EXPIRES_AT);
        this.issuerKeyId = f.bytes(ISSUER_KEY_ID, TrustedKeys.KEY_ID_LENGTH);
        if (expiresAt <= issuedAt || expiresAt - issuedAt > MAX_LIFETIME_SECONDS) {
            throw new InvalidMessageException("credential: lifetime must be within 72 hours");
        }
    }

    public static MerchantCredential decode(Signed envelope) throws InvalidMessageException {
        return new MerchantCredential(envelope, Fields.read("credential", envelope.bodyMap(), TYPE,
                MERCHANT_REF, POS_ID, POS_KEY, DISPLAY_NAME, ISSUED_AT, EXPIRES_AT, ISSUER_KEY_ID));
    }

    /** {@code displayName} is UTF-8 bytes; text strings are not allowed in signed data. */
    public static byte[] body(byte[] merchantRef, byte[] posId, ECPublicKey posKey, byte[] displayName,
            long issuedAt, long expiresAt, byte[] issuerKeyId) {
        Fields.requireLength("merchantRef", merchantRef, Fields.ID_LENGTH);
        Fields.requireLength("posId", posId, Fields.ID_LENGTH);
        Fields.requireLength("issuerKeyId", issuerKeyId, TrustedKeys.KEY_ID_LENGTH);
        return Cbor.encode(new Fields.Builder(TYPE)
                .bytes(MERCHANT_REF, merchantRef)
                .bytes(POS_ID, posId)
                .bytes(POS_KEY, P256.encodePublicKey(posKey))
                .bytes(DISPLAY_NAME, displayName)
                .uint(ISSUED_AT, issuedAt)
                .uint(EXPIRES_AT, expiresAt)
                .bytes(ISSUER_KEY_ID, issuerKeyId)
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

    public ECPublicKey posKey() {
        return posKey;
    }

    /** UTF-8 bytes. */
    public byte[] displayName() {
        return Fields.copy(displayName);
    }

    public long issuedAt() {
        return issuedAt;
    }

    public long expiresAt() {
        return expiresAt;
    }

    public byte[] issuerKeyId() {
        return Fields.copy(issuerKeyId);
    }
}
