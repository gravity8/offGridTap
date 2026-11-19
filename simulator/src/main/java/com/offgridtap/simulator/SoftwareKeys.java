package com.offgridtap.simulator;

import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.crypto.P256;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Single-use keys enforced in software, standing in for Android Keystore with
 * {@code setMaxUsageCount(1)}. Like the hardware, it survives app crashes: tests keep the same
 * instance across a simulated crash and reopen only the wallet.
 */
public final class SoftwareKeys implements SingleUseKeys {

    private final Map<String, List<KeyPair>> batches = new HashMap<>();
    private final Map<String, boolean[]> used = new HashMap<>();
    private int signatures;

    /** Software keys have no attestation: the chain is empty and the challenge is not used. */
    @Override
    public synchronized List<CreatedKey> create(String alias, int n, byte[] challenge) throws KeyStoreFailure {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            List<KeyPair> kps = new ArrayList<>();
            List<CreatedKey> created = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                KeyPair kp = g.generateKeyPair();
                kps.add(kp);
                created.add(new CreatedKey((ECPublicKey) kp.getPublic(), Collections.<byte[]>emptyList()));
            }
            batches.put(alias, kps);
            used.put(alias, new boolean[n]);
            return created;
        } catch (GeneralSecurityException e) {
            throw new KeyStoreFailure("key creation failed", e);
        }
    }

    @Override
    public synchronized byte[] sign(String alias, int index, byte[] body) throws KeyAlreadyUsed, KeyStoreFailure {
        List<KeyPair> kps = batches.get(alias);
        if (kps == null || index < 1 || index > kps.size()) {
            throw new KeyStoreFailure("no such key " + alias + "/" + index, null);
        }
        if (used.get(alias)[index - 1]) {
            throw new KeyAlreadyUsed("key " + index + " already signed");
        }
        used.get(alias)[index - 1] = true; // spent before the signature leaves, like the hardware
        try {
            byte[] sig = P256.sign(kps.get(index - 1).getPrivate(), body);
            signatures++;
            return sig;
        } catch (GeneralSecurityException e) {
            throw new KeyStoreFailure("signing failed", e);
        }
    }

    @Override
    public synchronized void delete(String alias) {
        batches.remove(alias);
        used.remove(alias);
    }

    /** Total signatures ever produced; lets tests prove no key signed twice. */
    public synchronized int signatureCount() {
        return signatures;
    }
}
