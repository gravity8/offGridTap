package com.offgridtap.phone;

import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The phone's single-use signing keys. On Android: Android Keystore keys with
 * {@code setMaxUsageCount(1)} and per-use device PIN or strong biometric, in StrongBox where
 * available. The hardware, not this code, is what guarantees a key signs only once.
 */
public interface SingleUseKeys {

    /**
     * Creates {@code n} single-use P-256 keys for a batch, in order, each attested with
     * {@code challenge} ({@code setAttestationChallenge} on Android). The challenge must come
     * from the platform first ({@link Platform#challenge}), so the platform can tell these keys
     * were made for this request and not replayed from an earlier one.
     */
    List<CreatedKey> create(String alias, int n, byte[] challenge) throws KeyStoreFailure;

    /** A new key and its attestation chain (DER, leaf first; empty for software keys). */
    final class CreatedKey {
        public final ECPublicKey publicKey;
        public final List<byte[]> attestationChain;

        public CreatedKey(ECPublicKey publicKey, List<byte[]> attestationChain) {
            this.publicKey = publicKey;
            this.attestationChain = Collections.unmodifiableList(new ArrayList<>(attestationChain));
        }
    }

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
