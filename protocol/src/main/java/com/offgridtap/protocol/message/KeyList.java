package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.protocol.crypto.TrustedKeys;
import java.security.InvalidKeyException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * Trusted-key list (message type 9), signed by the OffGridTap root key. It carries every other
 * OffGridTap key (batch, stamp, merchant credential, sync) with its purpose and revocation flag.
 * Its {@code list_version} only ever grows: a phone refuses a list older than the one it holds,
 * so an old list in which a now-revoked key was still valid can't be replayed.
 */
public final class KeyList {

    public static final long TYPE = 9;

    private static final long LIST_VERSION = 2;
    private static final long ISSUED_AT = 3;
    private static final long KEYS = 4;
    private static final long ROOT_KEY_ID = 5;

    private static final long K_ID = 0;
    private static final long K_PUBLIC_KEY = 1;
    private static final long K_PURPOSE = 2;
    private static final long K_REVOKED = 3;

    /** One OffGridTap key in the list. */
    public static final class Entry {
        private final byte[] keyId;
        private final byte[] publicKey;
        private final TrustedKeys.Purpose purpose;
        private final boolean revoked;

        public Entry(byte[] keyId, byte[] publicKey, TrustedKeys.Purpose purpose, boolean revoked) {
            Fields.requireLength("keyId", keyId, TrustedKeys.KEY_ID_LENGTH);
            Fields.requireLength("publicKey", publicKey, P256.PUBLIC_KEY_LENGTH);
            this.keyId = keyId.clone();
            this.publicKey = publicKey.clone();
            this.purpose = purpose;
            this.revoked = revoked;
        }

        public byte[] keyId() {
            return keyId.clone();
        }

        public byte[] publicKey() {
            return publicKey.clone();
        }

        public TrustedKeys.Purpose purpose() {
            return purpose;
        }

        public boolean revoked() {
            return revoked;
        }
    }

    private final Signed envelope;
    private final long version;
    private final long issuedAt;
    private final List<Entry> entries;
    private final TrustedKeys trustedKeys;

    private KeyList(Signed envelope, Fields f) throws InvalidMessageException {
        this.envelope = envelope;
        this.version = f.uint(LIST_VERSION);
        this.issuedAt = f.uint(ISSUED_AT);
        List<Entry> list = new ArrayList<>();
        TrustedKeys.Builder b = TrustedKeys.builder();
        for (CborValue.Map m : f.mapArray(KEYS)) {
            Fields k = Fields.of("key list entry", m, K_ID, K_PUBLIC_KEY, K_PURPOSE, K_REVOKED);
            long purpose = k.uint(K_PURPOSE);
            long revoked = k.uint(K_REVOKED);
            if (purpose >= TrustedKeys.Purpose.values().length || revoked > 1) {
                throw new InvalidMessageException("key list: bad purpose or revoked flag");
            }
            Entry e = new Entry(k.bytes(K_ID, TrustedKeys.KEY_ID_LENGTH),
                    k.bytes(K_PUBLIC_KEY, P256.PUBLIC_KEY_LENGTH),
                    TrustedKeys.Purpose.values()[(int) purpose], revoked == 1);
            try {
                if (e.revoked) {
                    b.addRevoked(e.keyId, P256.decodePublicKey(e.publicKey), e.purpose);
                } else {
                    b.add(e.keyId, P256.decodePublicKey(e.publicKey), e.purpose);
                }
            } catch (InvalidKeyException | IllegalArgumentException ex) {
                throw new InvalidMessageException("key list: invalid or duplicate key", ex);
            }
            list.add(e);
        }
        this.entries = Collections.unmodifiableList(list);
        this.trustedKeys = b.build();
    }

    /**
     * Decodes and checks the list against the root key the phone ships with: the list must name
     * that root and carry its valid signature.
     */
    public static KeyList verify(Signed envelope, RootKey root) throws InvalidMessageException {
        Fields f = Fields.read("key list", envelope.bodyMap(), TYPE, LIST_VERSION, ISSUED_AT, KEYS, ROOT_KEY_ID);
        if (!Arrays.equals(f.bytes(ROOT_KEY_ID, TrustedKeys.KEY_ID_LENGTH), root.keyId())) {
            throw new InvalidMessageException("key list: signed by another root");
        }
        if (!envelope.isSignedBy(root.key())) {
            throw new InvalidMessageException("key list: bad root signature");
        }
        return new KeyList(envelope, f);
    }

    /** Canonical body bytes, ready for the root key to sign. */
    public static byte[] body(long version, long issuedAt, List<Entry> keys, byte[] rootKeyId) {
        Fields.requireLength("rootKeyId", rootKeyId, TrustedKeys.KEY_ID_LENGTH);
        List<CborValue> items = new ArrayList<>();
        for (Entry e : keys) {
            TreeMap<Long, CborValue> m = new TreeMap<>();
            m.put(K_ID, new CborValue.Bytes(e.keyId));
            m.put(K_PUBLIC_KEY, new CborValue.Bytes(e.publicKey));
            m.put(K_PURPOSE, new CborValue.Uint(e.purpose.ordinal()));
            m.put(K_REVOKED, new CborValue.Uint(e.revoked ? 1 : 0));
            items.add(new CborValue.Map(m));
        }
        return Cbor.encode(new Fields.Builder(TYPE)
                .uint(LIST_VERSION, version)
                .uint(ISSUED_AT, issuedAt)
                .value(KEYS, new CborValue.Array(items))
                .bytes(ROOT_KEY_ID, rootKeyId)
                .build());
    }

    public Signed envelope() {
        return envelope;
    }

    public long version() {
        return version;
    }

    public long issuedAt() {
        return issuedAt;
    }

    public List<Entry> entries() {
        return entries;
    }

    public TrustedKeys trustedKeys() {
        return trustedKeys;
    }
}
