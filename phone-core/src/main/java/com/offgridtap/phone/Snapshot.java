package com.offgridtap.phone;

import com.offgridtap.protocol.cbor.Cbor;
import com.offgridtap.protocol.cbor.CborException;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Encodes phone state snapshots as CBOR maps with integer keys (same subset as the protocol). */
final class Snapshot {

    private Snapshot() {
    }

    /** Builds one map; absent (null) values are left out. */
    static final class Writer {
        private final TreeMap<Long, CborValue> map = new TreeMap<>();

        Writer uint(long key, long value) {
            map.put(key, new CborValue.Uint(value));
            return this;
        }

        Writer bytes(long key, byte[] value) {
            if (value != null) {
                map.put(key, new CborValue.Bytes(value));
            }
            return this;
        }

        Writer value(long key, CborValue value) {
            if (value != null) {
                map.put(key, value);
            }
            return this;
        }

        CborValue.Map build() {
            return new CborValue.Map(map);
        }

        byte[] encode() {
            return Cbor.encode(build());
        }
    }

    /** Reads one map. */
    static final class Reader {
        private final CborValue.Map map;

        Reader(CborValue.Map map) {
            this.map = map;
        }

        static Reader decode(byte[] bytes) throws IOException {
            try {
                CborValue v = Cbor.decode(bytes);
                if (!(v instanceof CborValue.Map)) {
                    throw new IOException("snapshot is not a map");
                }
                return new Reader((CborValue.Map) v);
            } catch (CborException e) {
                throw new IOException("corrupt snapshot: " + e.getMessage(), e);
            }
        }

        boolean has(long key) {
            return map.get(key) != null;
        }

        long uint(long key) throws IOException {
            CborValue v = map.get(key);
            if (!(v instanceof CborValue.Uint)) {
                throw new IOException("snapshot field " + key + " missing or not a number");
            }
            return ((CborValue.Uint) v).value();
        }

        byte[] bytes(long key) throws IOException {
            CborValue v = map.get(key);
            if (!(v instanceof CborValue.Bytes)) {
                throw new IOException("snapshot field " + key + " missing or not bytes");
            }
            return ((CborValue.Bytes) v).value();
        }

        byte[] bytesOrNull(long key) throws IOException {
            return has(key) ? bytes(key) : null;
        }

        Reader map(long key) throws IOException {
            CborValue v = map.get(key);
            if (!(v instanceof CborValue.Map)) {
                throw new IOException("snapshot field " + key + " missing or not a map");
            }
            return new Reader((CborValue.Map) v);
        }

        List<Reader> maps(long key) throws IOException {
            List<Reader> out = new ArrayList<>();
            CborValue v = map.get(key);
            if (v == null) {
                return out;
            }
            if (!(v instanceof CborValue.Array)) {
                throw new IOException("snapshot field " + key + " is not an array");
            }
            for (CborValue item : ((CborValue.Array) v).items()) {
                if (!(item instanceof CborValue.Map)) {
                    throw new IOException("snapshot field " + key + " holds a non-map");
                }
                out.add(new Reader((CborValue.Map) item));
            }
            return out;
        }

        List<byte[]> bytesList(long key) throws IOException {
            List<byte[]> out = new ArrayList<>();
            CborValue v = map.get(key);
            if (v == null) {
                return out;
            }
            if (!(v instanceof CborValue.Array)) {
                throw new IOException("snapshot field " + key + " is not an array");
            }
            for (CborValue item : ((CborValue.Array) v).items()) {
                if (!(item instanceof CborValue.Bytes)) {
                    throw new IOException("snapshot field " + key + " holds a non-bytes");
                }
                out.add(((CborValue.Bytes) item).value());
            }
            return out;
        }
    }

    static CborValue array(List<CborValue> items) {
        return new CborValue.Array(items);
    }

    static CborValue bytesArray(List<byte[]> items) {
        List<CborValue> out = new ArrayList<>();
        for (byte[] b : items) {
            out.add(new CborValue.Bytes(b));
        }
        return new CborValue.Array(out);
    }

    // ---- trusted-key lists ----

    static CborValue keyList(List<KeyListEntry> keys) {
        List<CborValue> out = new ArrayList<>();
        for (KeyListEntry k : keys) {
            out.add(new Writer()
                    .bytes(0, k.keyId)
                    .bytes(1, k.publicKey)
                    .uint(2, k.purpose.ordinal())
                    .uint(3, k.revoked ? 1 : 0)
                    .build());
        }
        return new CborValue.Array(out);
    }

    static List<KeyListEntry> keyList(Reader r, long key) throws IOException {
        List<KeyListEntry> out = new ArrayList<>();
        for (Reader k : r.maps(key)) {
            int purpose = (int) k.uint(2);
            if (purpose >= Purpose.values().length) {
                throw new IOException("unknown key purpose " + purpose);
            }
            out.add(new KeyListEntry(k.bytes(0), k.bytes(1), Purpose.values()[purpose], k.uint(3) == 1));
        }
        return out;
    }
}
