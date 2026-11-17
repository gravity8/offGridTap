package com.offgridtap.protocol.cbor;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Deterministic CBOR (RFC 8949 section 4.2.1) for the OffGridTap subset.
 *
 * <p>{@link #encode} always produces the one canonical encoding. {@link #decode} accepts only
 * canonical input and rejects everything else, so a message can never have two encodings with
 * two different hashes. Callers hash and verify the bytes they received, never re-encoded bytes.
 */
public final class Cbor {

    /** Deeper nesting than any OffGridTap message needs; bounds recursion on hostile input. */
    static final int MAX_DEPTH = 8;

    private static final int MAJOR_UINT = 0;
    private static final int MAJOR_BYTES = 2;
    private static final int MAJOR_ARRAY = 4;
    private static final int MAJOR_MAP = 5;

    private Cbor() {
    }

    public static byte[] encode(CborValue value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, value);
        return out.toByteArray();
    }

    /** Decodes exactly one value that must fill {@code input} completely. */
    public static CborValue decode(byte[] input) throws CborException {
        Reader reader = new Reader(input);
        CborValue value = reader.readValue(0);
        if (reader.pos != input.length) {
            throw new CborException("trailing bytes after value at offset " + reader.pos);
        }
        return value;
    }

    // ---- encoding ----

    private static void write(ByteArrayOutputStream out, CborValue value) {
        if (value instanceof CborValue.Uint) {
            writeHead(out, MAJOR_UINT, ((CborValue.Uint) value).value());
        } else if (value instanceof CborValue.Bytes) {
            byte[] bytes = ((CborValue.Bytes) value).unsafeValue();
            writeHead(out, MAJOR_BYTES, bytes.length);
            out.write(bytes, 0, bytes.length);
        } else if (value instanceof CborValue.Array) {
            List<CborValue> items = ((CborValue.Array) value).items();
            writeHead(out, MAJOR_ARRAY, items.size());
            for (CborValue item : items) {
                write(out, item);
            }
        } else if (value instanceof CborValue.Map) {
            java.util.SortedMap<Long, CborValue> entries = ((CborValue.Map) value).entries();
            writeHead(out, MAJOR_MAP, entries.size());
            for (java.util.Map.Entry<Long, CborValue> e : entries.entrySet()) {
                writeHead(out, MAJOR_UINT, e.getKey());
                write(out, e.getValue());
            }
        } else {
            throw new IllegalStateException("unknown CborValue type: " + value.getClass());
        }
    }

    /** Writes a major type and argument in the shortest form. */
    private static void writeHead(ByteArrayOutputStream out, int major, long arg) {
        int mt = major << 5;
        if (arg < 24) {
            out.write(mt | (int) arg);
        } else if (arg <= 0xFFL) {
            out.write(mt | 24);
            out.write((int) arg);
        } else if (arg <= 0xFFFFL) {
            out.write(mt | 25);
            writeBigEndian(out, arg, 2);
        } else if (arg <= 0xFFFFFFFFL) {
            out.write(mt | 26);
            writeBigEndian(out, arg, 4);
        } else {
            out.write(mt | 27);
            writeBigEndian(out, arg, 8);
        }
    }

    private static void writeBigEndian(ByteArrayOutputStream out, long v, int n) {
        for (int i = n - 1; i >= 0; i--) {
            out.write((int) (v >>> (8 * i)) & 0xFF);
        }
    }

    // ---- decoding ----

    private static final class Reader {
        private final byte[] in;
        private int pos;

        Reader(byte[] in) {
            this.in = in;
        }

        CborValue readValue(int depth) throws CborException {
            if (depth > MAX_DEPTH) {
                throw new CborException("nesting deeper than " + MAX_DEPTH);
            }
            int start = pos;
            int initial = readByte();
            int major = initial >>> 5;
            int info = initial & 0x1F;
            long arg = readArgument(info, start);

            switch (major) {
                case MAJOR_UINT:
                    return new CborValue.Uint(arg);
                case MAJOR_BYTES: {
                    int len = checkLength(arg, 1, start);
                    byte[] bytes = new byte[len];
                    System.arraycopy(in, pos, bytes, 0, len);
                    pos += len;
                    return new CborValue.Bytes(bytes);
                }
                case MAJOR_ARRAY: {
                    int count = checkLength(arg, 1, start);
                    List<CborValue> items = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        items.add(readValue(depth + 1));
                    }
                    return new CborValue.Array(items);
                }
                case MAJOR_MAP: {
                    int count = checkLength(arg, 2, start);
                    TreeMap<Long, CborValue> entries = new TreeMap<>();
                    long previousKey = -1;
                    for (int i = 0; i < count; i++) {
                        int keyStart = pos;
                        CborValue key = readValue(depth + 1);
                        if (!(key instanceof CborValue.Uint)) {
                            throw new CborException("map key is not an unsigned integer at offset " + keyStart);
                        }
                        long k = ((CborValue.Uint) key).value();
                        if (k <= previousKey) {
                            throw new CborException(k == previousKey
                                    ? "duplicate map key " + k + " at offset " + keyStart
                                    : "map keys out of order at offset " + keyStart);
                        }
                        previousKey = k;
                        entries.put(k, readValue(depth + 1));
                    }
                    return new CborValue.Map(entries);
                }
                default:
                    throw new CborException(describeForbidden(major) + " not allowed at offset " + start);
            }
        }

        /** Reads the argument and rejects anything not in shortest form. */
        private long readArgument(int info, int start) throws CborException {
            if (info < 24) {
                return info;
            }
            long value;
            long minimum;
            switch (info) {
                case 24:
                    value = readBigEndian(1);
                    minimum = 24;
                    break;
                case 25:
                    value = readBigEndian(2);
                    minimum = 0x100L;
                    break;
                case 26:
                    value = readBigEndian(4);
                    minimum = 0x10000L;
                    break;
                case 27:
                    value = readBigEndian(8);
                    if (value < 0) {
                        throw new CborException("integer above 2^63-1 at offset " + start);
                    }
                    minimum = 0x100000000L;
                    break;
                case 31:
                    throw new CborException("indefinite length at offset " + start);
                default:
                    throw new CborException("reserved additional info " + info + " at offset " + start);
            }
            if (value < minimum) {
                throw new CborException("integer not in shortest form at offset " + start);
            }
            return value;
        }

        /** Rejects lengths that cannot fit in the remaining input, before allocating anything. */
        private int checkLength(long arg, int minBytesPerItem, int start) throws CborException {
            long remaining = in.length - pos;
            if (arg > remaining / minBytesPerItem) {
                throw new CborException("length " + arg + " exceeds remaining input at offset " + start);
            }
            return (int) arg;
        }

        private int readByte() throws CborException {
            if (pos >= in.length) {
                throw new CborException("unexpected end of input at offset " + pos);
            }
            return in[pos++] & 0xFF;
        }

        private long readBigEndian(int n) throws CborException {
            long v = 0;
            for (int i = 0; i < n; i++) {
                v = (v << 8) | readByte();
            }
            return v;
        }
    }

    private static String describeForbidden(int major) {
        switch (major) {
            case 1:
                return "negative integer";
            case 3:
                return "text string";
            case 6:
                return "tag";
            default:
                return "float or simple value";
        }
    }
}
