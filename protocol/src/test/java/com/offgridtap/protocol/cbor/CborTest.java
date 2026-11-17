package com.offgridtap.protocol.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CborTest {

    // Every phone, merchant and the backend must produce the same bytes for the same message,
    // or signatures and hash links break. These expected bytes come from RFC 8949 Appendix A,
    // so they also hold for any other conforming implementation (e.g. the Kotlin side).
    @ParameterizedTest(name = "{0} encodes as {1}")
    @CsvSource({
        "0, 00",
        "1, 01",
        "10, 0a",
        "23, 17",
        "24, 1818",
        "25, 1819",
        "100, 1864",
        "1000, 1903e8",
        "1000000, 1a000f4240",
        "1000000000000, 1b000000e8d4a51000",
        "9223372036854775807, 1b7fffffffffffffff",
    })
    void uintEncodesInShortestFormPerRfc8949(long value, String hex) throws CborException {
        CborValue v = new CborValue.Uint(value);
        assertArrayEquals(hex(hex), Cbor.encode(v));
        assertEquals(v, Cbor.decode(hex(hex)));
    }

    @Test
    void byteStringsAndArraysMatchRfc8949() throws CborException {
        assertArrayEquals(hex("40"), Cbor.encode(new CborValue.Bytes(new byte[0])));
        assertArrayEquals(hex("4401020304"), Cbor.encode(new CborValue.Bytes(hex("01020304"))));
        assertArrayEquals(hex("83010203"), Cbor.encode(array(uint(1), uint(2), uint(3))));
        assertArrayEquals(hex("80"), Cbor.encode(array()));
    }

    // Two implementations that insert fields in different orders must still produce identical
    // bytes; otherwise the same entry would have two hashes.
    @Test
    void mapKeysAreAlwaysWrittenInAscendingOrder() {
        Map<Long, CborValue> insertedBackwards = new LinkedHashMap<>();
        insertedBackwards.put(3L, uint(4));
        insertedBackwards.put(1L, uint(2));
        assertArrayEquals(hex("a201020304"), Cbor.encode(new CborValue.Map(insertedBackwards)));
    }

    @Test
    void decodingThenEncodingReturnsTheSameBytes() throws CborException {
        byte[] input = hex("a3"            // map(3)
                + "00" + "01"               // 0: 1
                + "02" + "4401020304"       // 2: h'01020304'
                + "18" + "18" + "82" + "1819" + "40"); // 24: [25, h'']
        assertArrayEquals(input, Cbor.encode(Cbor.decode(input)));
    }

    // Rule 2: the merchant and backend refuse anything not in deterministic form, so nobody can
    // present one entry under two encodings. Each case is a valid CBOR encoding that a lenient
    // decoder would accept.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "23 written with 1 extra byte, 1817",
        "255 written with 2 bytes, 1900ff",
        "65535 written with 4 bytes, 1a0000ffff",
        "2^32-1 written with 8 bytes, 1b00000000ffffffff",
        "byte-string length not shortest, 580101",
        "array length not shortest, 980101",
        "map keys out of order, a203040102",
        "duplicate map key, a201020102",
        "map key written in long form, a1180101",
        "indefinite-length byte string, 5f4101ff",
        "indefinite-length array, 9f01ff",
        "indefinite-length map, bf0102ff",
    })
    void rejectsNonCanonicalEncodings(String why, String hex) {
        assertThrows(CborException.class, () -> Cbor.decode(hex(hex)), why);
    }

    // Rule 3: only uint, bstr, array and uint-keyed maps exist. Anything else is refused even
    // when it is canonical, so no implementation has to agree on float or Unicode handling.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "negative integer, 20",
        "text string, 6161",
        "half-precision float, f93c00",
        "double float, fb3ff0000000000000",
        "true, f5",
        "null, f6",
        "tag, c240",
        "byte-string map key, a1410101",
        "text map key, a1616101",
        "uint above 2^63-1, 1bffffffffffffffff",
        "reserved additional info, 1c",
    })
    void rejectsTypesOutsideTheSubset(String why, String hex) {
        assertThrows(CborException.class, () -> Cbor.decode(hex(hex)), why);
    }

    // Input arrives over NFC from an untrusted phone: malformed input must fail cleanly, never
    // allocate huge buffers or overflow the stack.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "empty input, ''",
        "trailing byte, 0000",
        "truncated argument, 1903",
        "truncated byte string, 4401",
        "byte-string length beyond input, 5affffffff",
        "array count beyond input, 9affffffff01",
        "map count beyond input, ba7fffffff0001",
    })
    void rejectsMalformedInput(String why, String hex) {
        assertThrows(CborException.class, () -> Cbor.decode(hex(hex)), why);
    }

    @Test
    void rejectsNestingDeeperThanAnyMessageNeeds() {
        byte[] deep = new byte[Cbor.MAX_DEPTH + 2];
        Arrays.fill(deep, (byte) 0x81); // [[[[...
        deep[deep.length - 1] = 0x00;
        assertThrows(CborException.class, () -> Cbor.decode(deep));
    }

    @Test
    void acceptsNestingUpToTheLimit() throws CborException {
        byte[] ok = new byte[Cbor.MAX_DEPTH + 1];
        Arrays.fill(ok, (byte) 0x81);
        ok[ok.length - 1] = 0x00;
        Cbor.decode(ok);
    }

    // ---- helpers ----

    private static CborValue uint(long v) {
        return new CborValue.Uint(v);
    }

    private static CborValue array(CborValue... items) {
        return new CborValue.Array(Arrays.asList(items));
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
