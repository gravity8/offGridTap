package com.offgridtap.protocol.crypto;

import java.nio.ByteBuffer;
import java.security.interfaces.ECPublicKey;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The OffGridTap public keys a verifier trusts, for one environment (sandbox and production
 * each have their own list). A signature counts only if its key is listed, has the purpose
 * that matches the message type, and is not revoked. Phones get it only as a {@code KeyList}
 * signed by the root key they ship with, and refresh it at every sync.
 */
public final class TrustedKeys {

    public static final int KEY_ID_LENGTH = 8;

    /** One OffGridTap key per job, so one leak doesn't compromise the others. */
    public enum Purpose {
        BATCH,
        STAMP,
        MERCHANT,
        /** Signs merchant sync answers (time, block list, limit). */
        SYNC
    }

    private static final class Entry {
        final ECPublicKey key;
        final Purpose purpose;
        final boolean revoked;

        Entry(ECPublicKey key, Purpose purpose, boolean revoked) {
            this.key = key;
            this.purpose = purpose;
            this.revoked = revoked;
        }
    }

    private final Map<ByteBuffer, Entry> entries;

    private TrustedKeys(Map<ByteBuffer, Entry> entries) {
        this.entries = Collections.unmodifiableMap(new HashMap<>(entries));
    }

    /**
     * The key to verify with, or null if {@code keyId} is unknown, revoked, or for another purpose.
     */
    public ECPublicKey keyFor(byte[] keyId, Purpose purpose) {
        if (keyId == null || keyId.length != KEY_ID_LENGTH) {
            return null;
        }
        Entry e = entries.get(ByteBuffer.wrap(keyId.clone()));
        if (e == null || e.revoked || e.purpose != purpose) {
            return null;
        }
        return e.key;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Map<ByteBuffer, Entry> entries = new HashMap<>();

        public Builder add(byte[] keyId, ECPublicKey key, Purpose purpose) {
            return put(keyId, key, purpose, false);
        }

        public Builder addRevoked(byte[] keyId, ECPublicKey key, Purpose purpose) {
            return put(keyId, key, purpose, true);
        }

        private Builder put(byte[] keyId, ECPublicKey key, Purpose purpose, boolean revoked) {
            if (keyId.length != KEY_ID_LENGTH) {
                throw new IllegalArgumentException("key ID must be " + KEY_ID_LENGTH + " bytes");
            }
            ByteBuffer id = ByteBuffer.wrap(keyId.clone());
            if (entries.containsKey(id)) {
                throw new IllegalArgumentException("duplicate key ID");
            }
            entries.put(id, new Entry(key, purpose, revoked));
            return this;
        }

        public TrustedKeys build() {
            return new TrustedKeys(entries);
        }
    }
}
