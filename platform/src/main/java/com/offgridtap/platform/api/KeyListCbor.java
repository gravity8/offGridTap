package com.offgridtap.platform.api;

import com.offgridtap.platform.keys.IssuerKeys;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.P256;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** The trusted-key list as sent to phones: public keys only. */
public final class KeyListCbor {

    private KeyListCbor() {
    }

    public static CborValue encode(List<IssuerKeys.PublicEntry> keys) {
        List<CborValue> out = new ArrayList<>();
        for (IssuerKeys.PublicEntry k : keys) {
            TreeMap<Long, CborValue> m = new TreeMap<>();
            m.put(0L, new CborValue.Bytes(k.keyId()));
            m.put(1L, new CborValue.Bytes(P256.encodePublicKey(k.publicKey())));
            m.put(2L, new CborValue.Uint(k.purpose().ordinal()));
            m.put(3L, new CborValue.Uint(k.revoked() ? 1 : 0));
            out.add(new CborValue.Map(m));
        }
        return new CborValue.Array(out);
    }
}
