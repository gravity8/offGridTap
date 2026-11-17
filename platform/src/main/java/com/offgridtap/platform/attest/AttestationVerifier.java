package com.offgridtap.platform.attest;

import java.security.interfaces.ECPublicKey;
import java.util.List;

/** Verifies that a phone key is a genuine hardware key with the properties we need. */
public interface AttestationVerifier {

    /** A key that passed, with its tier and where the verdict came from. */
    record AttestedKey(ECPublicKey publicKey, AttestationPolicy.Tier tier, String source) {
    }

    /**
     * @param chain DER certificates, leaf first (empty in simulator mode)
     * @param publicKey the claimed key (65 bytes); must match the attested leaf when there is one
     * @param challenge the nonce the key must have been created with
     */
    AttestedKey verify(List<byte[]> chain, byte[] publicKey, byte[] challenge, AttestationPolicy.KeyKind kind)
            throws AttestationException;

    /** "GOOGLE" or "SIMULATOR"; stored with every enrolment. */
    String source();
}
