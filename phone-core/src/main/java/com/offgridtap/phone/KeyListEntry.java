package com.offgridtap.phone;

import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import java.security.InvalidKeyException;
import java.util.List;

/** One OffGridTap key from the trusted-key list the platform sends at every sync. */
public final class KeyListEntry {

    final byte[] keyId;
    final byte[] publicKey;
    final Purpose purpose;
    final boolean revoked;

    public KeyListEntry(byte[] keyId, byte[] publicKey, Purpose purpose, boolean revoked) {
        this.keyId = keyId.clone();
        this.publicKey = publicKey.clone();
        this.purpose = purpose;
        this.revoked = revoked;
    }

    /** Builds the verifier's key list; rejects any key not on P-256. */
    public static TrustedKeys toTrustedKeys(List<KeyListEntry> list) throws InvalidKeyException {
        TrustedKeys.Builder b = TrustedKeys.builder();
        for (KeyListEntry e : list) {
            if (e.revoked) {
                b.addRevoked(e.keyId, P256.decodePublicKey(e.publicKey), e.purpose);
            } else {
                b.add(e.keyId, P256.decodePublicKey(e.publicKey), e.purpose);
            }
        }
        return b.build();
    }
}
