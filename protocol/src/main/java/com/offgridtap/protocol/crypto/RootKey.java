package com.offgridtap.protocol.crypto;

import java.security.interfaces.ECPublicKey;

/**
 * The OffGridTap root public key a phone ships with (one per environment). It signs only key
 * lists; every other OffGridTap key reaches the phone in a key list signed by it. Whoever
 * answers the phone's first network call therefore can't choose which keys it trusts.
 */
public final class RootKey {

    private final byte[] keyId;
    private final ECPublicKey key;

    public RootKey(byte[] keyId, ECPublicKey key) {
        if (keyId == null || keyId.length != TrustedKeys.KEY_ID_LENGTH) {
            throw new IllegalArgumentException("root key ID must be " + TrustedKeys.KEY_ID_LENGTH + " bytes");
        }
        if (key == null) {
            throw new IllegalArgumentException("root key missing");
        }
        this.keyId = keyId.clone();
        this.key = key;
    }

    public byte[] keyId() {
        return keyId.clone();
    }

    public ECPublicKey key() {
        return key;
    }
}
