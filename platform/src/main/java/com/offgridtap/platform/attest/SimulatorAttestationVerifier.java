package com.offgridtap.platform.attest;

import com.offgridtap.protocol.crypto.P256;
import java.security.InvalidKeyException;
import java.util.List;

/**
 * Accepts software keys with no attestation, so the simulator can talk to a real platform.
 * <b>Sandbox only</b>: the startup guard refuses to start with this while production issuer keys
 * are loaded, and every device enrolled through it is recorded with source {@code SIMULATOR}.
 */
public final class SimulatorAttestationVerifier implements AttestationVerifier {

    @Override
    public AttestedKey verify(List<byte[]> chain, byte[] publicKey, byte[] challenge, AttestationPolicy.KeyKind kind)
            throws AttestationException {
        try {
            return new AttestedKey(P256.decodePublicKey(publicKey), AttestationPolicy.Tier.A, source());
        } catch (InvalidKeyException e) {
            throw new AttestationException("invalid public key", e);
        }
    }

    @Override
    public String source() {
        return "SIMULATOR";
    }
}
