package com.offgridtap.phone;

import java.security.interfaces.ECPublicKey;
import java.util.List;

/**
 * The phone's single-use signing keys. On Android: Android Keystore keys with
 * {@code setMaxUsageCount(1)} and per-use device PIN or strong biometric, in StrongBox where
 * available. The hardware, not this code, is what guarantees a key signs only once.
 */
public interface SingleUseKeys {

    /** Creates {@code n} single-use P-256 keys for a batch and returns their public keys in order. */
    List<ECPublicKey> create(String alias, int n) throws KeyStoreFailure;

    /**
     * Signs {@code body} with key {@code index} (1-based) and returns the raw low-S signature.
     *
     * @throws KeyAlreadyUsed if the key has already signed: the hardware refused
     */
    byte[] sign(String alias, int index, byte[] body) throws KeyAlreadyUsed, KeyStoreFailure;

    /** Deletes every key of the batch. */
    void delete(String alias);

    final class KeyAlreadyUsed extends Exception {
        public KeyAlreadyUsed(String message) {
            super(message);
        }
    }

    final class KeyStoreFailure extends Exception {
        public KeyStoreFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
