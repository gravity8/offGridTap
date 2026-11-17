package com.offgridtap.simulator;

import com.offgridtap.phone.Signer;
import com.offgridtap.protocol.crypto.P256;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;

/** An ordinary P-256 key in memory: POS keys and the fake platform's issuer keys. */
public final class SoftwareSigner implements Signer {

    private final KeyPair keyPair;

    public SoftwareSigner() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            keyPair = g.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public byte[] sign(byte[] body) throws GeneralSecurityException {
        return P256.sign(keyPair.getPrivate(), body);
    }

    public ECPublicKey publicKey() {
        return (ECPublicKey) keyPair.getPublic();
    }
}
