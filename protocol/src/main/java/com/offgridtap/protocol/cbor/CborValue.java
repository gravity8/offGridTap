package com.offgridtap.protocol.cbor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * A value in the OffGridTap CBOR subset: unsigned integer, byte string, array, or map with
 * unsigned integer keys. Nothing else exists, so nothing else can be encoded.
 */
public abstract class CborValue {

    private CborValue() {
    }

    /** Unsigned integer, 0 to {@link Long#MAX_VALUE}. */
    public static final class Uint extends CborValue {
        private final long value;

        public Uint(long value) {
            if (value < 0) {
                throw new IllegalArgumentException("unsigned integer must be >= 0: " + value);
            }
            this.value = value;
        }

        public long value() {
            return value;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Uint && ((Uint) o).value == value;
        }

        @Override
        public int hashCode() {
            return Long.hashCode(value);
        }

        @Override
        public String toString() {
            return Long.toString(value);
        }
    }

    /** Byte string. */
    public static final class Bytes extends CborValue {
        private final byte[] value;

        public Bytes(byte[] value) {
            this.value = value.clone();
        }

        public byte[] value() {
            return value.clone();
        }

        public int length() {
            return value.length;
        }

        byte[] unsafeValue() {
            return value;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Bytes && Arrays.equals(((Bytes) o).value, value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("h'");
            for (byte b : value) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.append('\'').toString();
        }
    }

    /** Array of values. */
    public static final class Array extends CborValue {
        private final List<CborValue> items;

        public Array(List<CborValue> items) {
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
        }

        public List<CborValue> items() {
            return items;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Array && ((Array) o).items.equals(items);
        }

        @Override
        public int hashCode() {
            return items.hashCode();
        }

        @Override
        public String toString() {
            return items.toString();
        }
    }

    /**
     * Map with unsigned integer keys. Kept sorted by key: for unsigned integers, numeric order
     * is the same as the bytewise order of their canonical encodings (RFC 8949 section 4.2.1).
     */
    public static final class Map extends CborValue {
        private final SortedMap<Long, CborValue> entries;

        public Map(java.util.Map<Long, CborValue> entries) {
            for (Long key : entries.keySet()) {
                if (key == null || key < 0) {
                    throw new IllegalArgumentException("map key must be an unsigned integer: " + key);
                }
            }
            this.entries = Collections.unmodifiableSortedMap(new TreeMap<>(entries));
        }

        public SortedMap<Long, CborValue> entries() {
            return entries;
        }

        /** The value for {@code key}, or null if absent. */
        public CborValue get(long key) {
            return entries.get(key);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Map && ((Map) o).entries.equals(entries);
        }

        @Override
        public int hashCode() {
            return entries.hashCode();
        }

        @Override
        public String toString() {
            return entries.toString();
        }
    }
}
