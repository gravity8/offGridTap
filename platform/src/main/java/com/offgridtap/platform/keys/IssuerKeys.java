package com.offgridtap.platform.keys;

import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.Signed;
import java.security.interfaces.ECPublicKey;
import java.util.List;

/**
 * OffGridTap's signing keys, one per job (batch certificates, freshness stamps, merchant
 * credentials, merchant sync answers). Today: local keys in a gitignored file. Later: Cloud KMS, where the private keys
 * never leave the HSM. Callers never see a private key.
 */
public interface IssuerKeys {

    enum Environment { SANDBOX, PRODUCTION }

    /** Which environment these keys belong to. Sandbox and production never share keys. */
    Environment environment();

    /** 8-byte key ID of the current key for {@code purpose}; goes into every object it signs. */
    byte[] keyId(Purpose purpose);

    /** Signs {@code body} with the key for {@code purpose}, raw low-S, as an envelope. */
    Signed sign(Purpose purpose, byte[] body);

    /** Every public key a verifier should know, with purpose and revocation flag. */
    List<PublicEntry> publicKeys();

    record PublicEntry(byte[] keyId, ECPublicKey publicKey, Purpose purpose, boolean revoked) {
    }
}
