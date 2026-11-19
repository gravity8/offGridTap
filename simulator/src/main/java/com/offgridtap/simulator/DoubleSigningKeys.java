package com.offgridtap.simulator;

import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.crypto.P256;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Keys that sign as often as asked: what broken Keystore hardware would look like. Lets tests
 * produce two different entries at the same position (a rollback double-spend) to prove the
 * platform catches it. Never anything but a test double.
 */
public final class DoubleSigningKeys implements SingleUseKeys {

    private final Map<String, List<KeyPair>> batches = new HashMap<>();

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
                created.add(new CreatedKey((ECPublicKey) kp.getPublic(), new ArrayList<byte[]>()));
            }
            batches.put(alias, kps);
            return created;
        } catch (GeneralSecurityException e) {
            throw new KeyStoreFailure("create", e);
        }
    }

    @Override
    public synchronized byte[] sign(String alias, int index, byte[] body) throws KeyStoreFailure {
        try {
            return P256.sign(batches.get(alias).get(index - 1).getPrivate(), body);
        } catch (GeneralSecurityException e) {
            throw new KeyStoreFailure("sign", e);
        }
    }

    @Override
    public synchronized void delete(String alias) {
        batches.remove(alias);
    }
}
