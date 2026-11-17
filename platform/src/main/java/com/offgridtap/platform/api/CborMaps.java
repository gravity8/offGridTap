package com.offgridtap.platform.api;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.cbor.CborValue;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Reading and writing the CBOR maps in API payloads (docs/api.md). Strict: bad input → 400. */
public final class CborMaps {

    private CborMaps() {
    }

    public static CborValue.Map decode(byte[] body) {
        try {
            CborValue v = Cbor.decode(body);
            if (v instanceof CborValue.Map m) {
                return m;
            }
        } catch (CborException e) {
            // fall through
        }
        throw ApiException.badRequest("MALFORMED");
    }

    public static byte[] bytes(CborValue.Map m, long key, int min, int max) {
        if (m.get(key) instanceof CborValue.Bytes b && b.length() >= min && b.length() <= max) {
            return b.value();
        }
        throw ApiException.badRequest("MALFORMED");
    }

    public static byte[] bytesOrNull(CborValue.Map m, long key, int min, int max) {
        return m.get(key) == null ? null : bytes(m, key, min, max);
    }

    public static long uint(CborValue.Map m, long key) {
        if (m.get(key) instanceof CborValue.Uint u) {
            return u.value();
        }
        throw ApiException.badRequest("MALFORMED");
    }

    public static List<CborValue> array(CborValue.Map m, long key, int maxItems) {
        if (m.get(key) instanceof CborValue.Array a && a.items().size() <= maxItems) {
            return a.items();
        }
        throw ApiException.badRequest("MALFORMED");
    }

    /** An optional array of byte strings (e.g. a certificate chain); empty if absent. */
    public static List<byte[]> bytesList(CborValue.Map m, long key, int maxItems, int maxBytes) {
        List<byte[]> out = new ArrayList<>();
        if (m.get(key) == null) {
            return out;
        }
        for (CborValue v : array(m, key, maxItems)) {
            if (!(v instanceof CborValue.Bytes b) || b.length() > maxBytes) {
                throw ApiException.badRequest("MALFORMED");
            }
            out.add(b.value());
        }
        return out;
    }

    /** Builds a response map. */
    public static final class Builder {
        private final TreeMap<Long, CborValue> map = new TreeMap<>();

        public Builder bytes(long key, byte[] value) {
            map.put(key, new CborValue.Bytes(value));
            return this;
        }

        public Builder uint(long key, long value) {
            map.put(key, new CborValue.Uint(value));
            return this;
        }

        public Builder value(long key, CborValue value) {
            map.put(key, value);
            return this;
        }

        public byte[] encode() {
            return Cbor.encode(new CborValue.Map(map));
        }
    }

    public static Builder builder() {
        return new Builder();
    }
}
