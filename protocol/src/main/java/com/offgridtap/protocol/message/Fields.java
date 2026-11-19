package com.offgridtap.protocol.message;

import com.offgridtap.protocol.cbor.CborValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

/**
 * Strict reader for a message body map: every listed key has the right type, and any key not
 * allowed for this message is an error. Also builds body maps for encoding.
 */
final class Fields {

    static final long KEY_TYPE = 0;
    static final long KEY_VERSION = 1;
    static final long VERSION = 1;

    static final int ID_LENGTH = 16;
    static final int HASH_LENGTH = 32;

    private final String message;
    private final CborValue.Map map;

    private Fields(String message, CborValue.Map map) {
        this.message = message;
        this.map = map;
    }

    /**
     * Checks the body is this message type, version 1, and uses only {@code allowed} keys.
     * Keys 0 (type) and 1 (version) are always allowed and required.
     */
    static Fields read(String message, CborValue.Map map, long type, long... allowed)
            throws InvalidMessageException {
        Set<Long> ok = new HashSet<>();
        ok.add(KEY_TYPE);
        ok.add(KEY_VERSION);
        for (long k : allowed) {
            ok.add(k);
        }
        for (Long k : map.entries().keySet()) {
            if (!ok.contains(k)) {
                throw new InvalidMessageException(message + ": unexpected field " + k);
            }
        }
        Fields f = new Fields(message, map);
        if (f.uint(KEY_TYPE) != type) {
            throw new InvalidMessageException(message + ": wrong message type");
        }
        if (f.uint(KEY_VERSION) != VERSION) {
            throw new InvalidMessageException(message + ": unsupported version");
        }
        return f;
    }

    boolean has(long key) {
        return map.get(key) != null;
    }

    long uint(long key) throws InvalidMessageException {
        CborValue v = require(key);
        if (!(v instanceof CborValue.Uint)) {
            throw new InvalidMessageException(message + ": field " + key + " must be an unsigned integer");
        }
        return ((CborValue.Uint) v).value();
    }

    byte[] bytes(long key, int exactLength) throws InvalidMessageException {
        return bytes(key, exactLength, exactLength);
    }

    byte[] bytes(long key, int minLength, int maxLength) throws InvalidMessageException {
        return asBytes(require(key), key, minLength, maxLength);
    }

    long[] uintArray(long key) throws InvalidMessageException {
        List<CborValue> items = array(key);
        long[] out = new long[items.size()];
        for (int i = 0; i < out.length; i++) {
            if (!(items.get(i) instanceof CborValue.Uint)) {
                throw new InvalidMessageException(message + ": field " + key + " must hold unsigned integers");
            }
            out[i] = ((CborValue.Uint) items.get(i)).value();
        }
        return out;
    }

    List<byte[]> bytesArray(long key, int exactLength) throws InvalidMessageException {
        List<byte[]> out = new ArrayList<>();
        for (CborValue item : array(key)) {
            out.add(asBytes(item, key, exactLength, exactLength));
        }
        return out;
    }

    /** An array of maps (e.g. key list entries). Each map is then read with {@link #of}. */
    List<CborValue.Map> mapArray(long key) throws InvalidMessageException {
        List<CborValue.Map> out = new ArrayList<>();
        for (CborValue item : array(key)) {
            if (!(item instanceof CborValue.Map)) {
                throw new InvalidMessageException(message + ": field " + key + " must hold maps");
            }
            out.add((CborValue.Map) item);
        }
        return out;
    }

    /** Strict reader for a nested map that has no type or version keys of its own. */
    static Fields of(String message, CborValue.Map map, long... allowed) throws InvalidMessageException {
        Set<Long> ok = new HashSet<>();
        for (long k : allowed) {
            ok.add(k);
        }
        for (Long k : map.entries().keySet()) {
            if (!ok.contains(k)) {
                throw new InvalidMessageException(message + ": unexpected field " + k);
            }
        }
        return new Fields(message, map);
    }

    private List<CborValue> array(long key) throws InvalidMessageException {
        CborValue v = require(key);
        if (!(v instanceof CborValue.Array)) {
            throw new InvalidMessageException(message + ": field " + key + " must be an array");
        }
        return ((CborValue.Array) v).items();
    }

    private byte[] asBytes(CborValue v, long key, int min, int max) throws InvalidMessageException {
        if (!(v instanceof CborValue.Bytes)) {
            throw new InvalidMessageException(message + ": field " + key + " must be a byte string");
        }
        byte[] b = ((CborValue.Bytes) v).value();
        if (b.length < min || b.length > max) {
            throw new InvalidMessageException(message + ": field " + key + " has wrong length " + b.length);
        }
        return b;
    }

    private CborValue require(long key) throws InvalidMessageException {
        CborValue v = map.get(key);
        if (v == null) {
            throw new InvalidMessageException(message + ": missing field " + key);
        }
        return v;
    }

    // ---- building bodies ----

    static final class Builder {
        private final TreeMap<Long, CborValue> map = new TreeMap<>();

        Builder(long type) {
            map.put(KEY_TYPE, new CborValue.Uint(type));
            map.put(KEY_VERSION, new CborValue.Uint(VERSION));
        }

        Builder uint(long key, long value) {
            map.put(key, new CborValue.Uint(value));
            return this;
        }

        Builder bytes(long key, byte[] value) {
            map.put(key, new CborValue.Bytes(value));
            return this;
        }

        Builder uintArray(long key, long[] values) {
            List<CborValue> items = new ArrayList<>();
            for (long v : values) {
                items.add(new CborValue.Uint(v));
            }
            map.put(key, new CborValue.Array(items));
            return this;
        }

        Builder bytesArray(long key, List<byte[]> values) {
            List<CborValue> items = new ArrayList<>();
            for (byte[] v : values) {
                items.add(new CborValue.Bytes(v));
            }
            map.put(key, new CborValue.Array(items));
            return this;
        }

        Builder value(long key, CborValue value) {
            map.put(key, value);
            return this;
        }

        CborValue.Map build() {
            return new CborValue.Map(map);
        }
    }

    static void requireLength(String what, byte[] value, int length) {
        if (value == null || value.length != length) {
            throw new IllegalArgumentException(what + " must be " + length + " bytes");
        }
    }

    static byte[] copy(byte[] b) {
        return b == null ? null : Arrays.copyOf(b, b.length);
    }
}
