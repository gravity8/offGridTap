package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import java.security.InvalidKeyException;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Batch certificate (message type 1). Signed by an OffGridTap batch key. */
public final class BatchCertificate {

    public static final long TYPE = 1;

    private static final long BATCH_ID = 2;
    private static final long CUSTOMER_REF = 3;
    private static final long MODEL = 4;
    private static final long TIER = 5;
    private static final long LIMIT = 6;
    private static final long KEYS = 7;
    private static final long ISSUED_AT = 8;
    private static final long EXPIRES_AT = 9;
    private static final long ISSUER_KEY_ID = 10;
    private static final long HOLD_REF = 11;
    private static final long BALANCE_CHECKED_AT = 12;

    /** What backs the batch. Only C is implemented; A and B are reserved so they're never designed out. */
    public enum Model {
        A(1), B(2), C(3);

        final long code;

        Model(long code) {
            this.code = code;
        }

        static Model of(long code) throws InvalidMessageException {
            for (Model m : values()) {
                if (m.code == code) {
                    return m;
                }
            }
            throw new InvalidMessageException("certificate: unknown model " + code);
        }
    }

    /** Where the phone enforces single use: A = StrongBox, B = TEE. */
    public enum Tier {
        A(1), B(2);

        final long code;

        Tier(long code) {
            this.code = code;
        }

        static Tier of(long code) throws InvalidMessageException {
            for (Tier t : values()) {
                if (t.code == code) {
                    return t;
                }
            }
            throw new InvalidMessageException("certificate: unknown device tier " + code);
        }
    }

    private final Signed envelope;
    private final byte[] batchId;
    private final byte[] customerRef;
    private final Model model;
    private final Tier tier;
    private final long limit;
    private final List<ECPublicKey> keys;
    private final long issuedAt;
    private final long expiresAt;
    private final byte[] issuerKeyId;
    private final byte[] holdRef;
    private final Long balanceCheckedAt;

    private BatchCertificate(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.batchId = f.bytes(BATCH_ID, Fields.ID_LENGTH);
        this.customerRef = f.bytes(CUSTOMER_REF, Fields.ID_LENGTH);
        this.model = Model.of(f.uint(MODEL));
        this.tier = Tier.of(f.uint(TIER));
        this.limit = f.uint(LIMIT);
        List<ECPublicKey> ks = new ArrayList<>();
        for (byte[] k : f.bytesArray(KEYS, P256.PUBLIC_KEY_LENGTH)) {
            try {
                ks.add(P256.decodePublicKey(k));
            } catch (InvalidKeyException e) {
                throw new InvalidMessageException("certificate: invalid public key", e);
            }
        }
        if (ks.isEmpty()) {
            throw new InvalidMessageException("certificate: no keys");
        }
        this.keys = Collections.unmodifiableList(ks);
        this.issuedAt = f.uint(ISSUED_AT);
        this.expiresAt = f.uint(EXPIRES_AT);
        this.issuerKeyId = f.bytes(ISSUER_KEY_ID, TrustedKeys.KEY_ID_LENGTH);
        // Model-specific fields: present for their model, absent otherwise.
        this.holdRef = model == Model.C ? f.bytes(HOLD_REF, 1, 64) : null;
        if (model != Model.C && f.has(HOLD_REF)) {
            throw new InvalidMessageException("certificate: hold_ref only allowed for model C");
        }
        this.balanceCheckedAt = model == Model.A ? f.uint(BALANCE_CHECKED_AT) : null;
        if (model != Model.A && f.has(BALANCE_CHECKED_AT)) {
            throw new InvalidMessageException("certificate: balance_checked_at only allowed for model A");
        }
    }

    public static BatchCertificate decode(Signed envelope) throws InvalidMessageException {
        Fields f = Fields.read("certificate", envelope.bodyMap(), TYPE, BATCH_ID, CUSTOMER_REF, MODEL,
                TIER, LIMIT, KEYS, ISSUED_AT, EXPIRES_AT, ISSUER_KEY_ID, HOLD_REF, BALANCE_CHECKED_AT);
        return new BatchCertificate(envelope, f);
    }

    /** Canonical body bytes for a Model C certificate, ready to sign. */
    public static byte[] modelCBody(byte[] batchId, byte[] customerRef, Tier tier, long limit,
            List<ECPublicKey> keys, long issuedAt, long expiresAt, byte[] issuerKeyId, byte[] holdRef) {
        Fields.requireLength("batchId", batchId, Fields.ID_LENGTH);
        Fields.requireLength("customerRef", customerRef, Fields.ID_LENGTH);
        Fields.requireLength("issuerKeyId", issuerKeyId, TrustedKeys.KEY_ID_LENGTH);
        List<byte[]> encodedKeys = new ArrayList<>();
        for (ECPublicKey k : keys) {
            encodedKeys.add(P256.encodePublicKey(k));
        }
        return Cbor.encode(new Fields.Builder(TYPE)
                .bytes(BATCH_ID, batchId)
                .bytes(CUSTOMER_REF, customerRef)
                .uint(MODEL, Model.C.code)
                .uint(TIER, tier.code)
                .uint(LIMIT, limit)
                .bytesArray(KEYS, encodedKeys)
                .uint(ISSUED_AT, issuedAt)
                .uint(EXPIRES_AT, expiresAt)
                .bytes(ISSUER_KEY_ID, issuerKeyId)
                .bytes(HOLD_REF, holdRef)
                .build());
    }

    public Signed envelope() {
        return envelope;
    }

    public byte[] batchId() {
        return Fields.copy(batchId);
    }

    public byte[] customerRef() {
        return Fields.copy(customerRef);
    }

    public Model model() {
        return model;
    }

    public Tier tier() {
        return tier;
    }

    /** L, in kobo. */
    public long limit() {
        return limit;
    }

    /** pk1..pkn in order; entry j is signed by {@code keys().get(j - 1)}. */
    public List<ECPublicKey> keys() {
        return keys;
    }

    public int keyCount() {
        return keys.size();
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

    /** Model C only; null otherwise. */
    public byte[] holdRef() {
        return Fields.copy(holdRef);
    }

    /** Model A only; null otherwise. */
    public Long balanceCheckedAt() {
        return balanceCheckedAt;
    }
}
