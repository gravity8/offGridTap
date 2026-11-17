package com.offgridtap.protocol.nfc;

import java.util.Arrays;

/**
 * Short ISO 7816-4 APDUs for the OffGridTap NFC transport (docs/protocol.md, "NFC transport").
 * Builds what the reader sends, parses what the card receives, and builds and parses answers.
 * Pure byte handling: the Android SDKs wire it into {@code IsoDep} and {@code HostApduService}.
 */
public final class Apdu {

    public static final byte[] AID = {(byte) 0xF0, 0x4F, 0x47, 0x54, 0x01};

    public static final int CLA_ISO = 0x00;
    public static final int CLA_PROPRIETARY = 0x80;
    public static final int INS_SELECT = 0xA4;
    public static final int INS_PUT = 0x20;
    public static final int INS_GET = 0x30;

    public static final int MAX_COMMAND_DATA = 255;
    public static final int MAX_RESPONSE_DATA = 256;

    /** Message kinds, in P1. On a PUT, bit 7 of P1 marks the last chunk. */
    public static final int KIND_REQUEST = 0x01;
    public static final int KIND_BUNDLE = 0x02;
    public static final int KIND_ACCEPTANCE = 0x03;
    public static final int LAST_CHUNK = 0x80;

    /** Status words. */
    public static final int SW_OK = 0x9000;
    public static final int SW_WRONG_LENGTH = 0x6700;
    public static final int SW_BAD_P1_P2 = 0x6A86;
    public static final int SW_UNKNOWN_INS = 0x6D00;
    public static final int SW_UNKNOWN_CLA = 0x6E00;
    public static final int SW_WRONG_STATE = 0x6985;
    public static final int SW_TOO_LARGE = 0x6A84;
    public static final int SW_ACCEPTANCE_INVALID = 0x6984;

    private Apdu() {
    }

    /** A parsed command APDU. {@code le} is -1 when absent; 256 when encoded as 00. */
    public static final class Command {
        public final int cla;
        public final int ins;
        public final int p1;
        public final int p2;
        private final byte[] data;
        public final int le;

        Command(int cla, int ins, int p1, int p2, byte[] data, int le) {
            this.cla = cla;
            this.ins = ins;
            this.p1 = p1;
            this.p2 = p2;
            this.data = data;
            this.le = le;
        }

        public byte[] data() {
            return data.clone();
        }
    }

    /** Thrown for bytes that are not a well-formed short APDU; carries the status word to answer. */
    public static final class MalformedApduException extends Exception {
        public final int statusWord;

        MalformedApduException(String message, int statusWord) {
            super(message);
            this.statusWord = statusWord;
        }
    }

    // ---- reader side: building commands ----

    public static byte[] select() {
        byte[] out = new byte[5 + AID.length + 1];
        out[0] = (byte) CLA_ISO;
        out[1] = (byte) INS_SELECT;
        out[2] = 0x04; // select by name
        out[3] = 0x00; // first or only occurrence
        out[4] = (byte) AID.length;
        System.arraycopy(AID, 0, out, 5, AID.length);
        out[out.length - 1] = 0x00; // Le: up to 256
        return out;
    }

    public static byte[] put(int kind, int index, boolean last, byte[] chunk) {
        if (chunk.length == 0 || chunk.length > MAX_COMMAND_DATA) {
            throw new IllegalArgumentException("chunk must be 1.." + MAX_COMMAND_DATA + " bytes");
        }
        checkKindAndIndex(kind, index);
        byte[] out = new byte[5 + chunk.length];
        out[0] = (byte) CLA_PROPRIETARY;
        out[1] = (byte) INS_PUT;
        out[2] = (byte) (kind | (last ? LAST_CHUNK : 0));
        out[3] = (byte) index;
        out[4] = (byte) chunk.length;
        System.arraycopy(chunk, 0, out, 5, chunk.length);
        return out;
    }

    public static byte[] get(int kind, int index) {
        checkKindAndIndex(kind, index);
        return new byte[] {(byte) CLA_PROPRIETARY, (byte) INS_GET, (byte) kind, (byte) index, 0x00};
    }

    // ---- card side: parsing commands ----

    /** Parses a short APDU in any of the four ISO cases. */
    public static Command parse(byte[] apdu) throws MalformedApduException {
        if (apdu == null || apdu.length < 4) {
            throw new MalformedApduException("APDU shorter than header", SW_WRONG_LENGTH);
        }
        int cla = apdu[0] & 0xFF;
        int ins = apdu[1] & 0xFF;
        int p1 = apdu[2] & 0xFF;
        int p2 = apdu[3] & 0xFF;
        byte[] data = new byte[0];
        int le = -1;
        int rest = apdu.length - 4;
        if (rest == 1) {
            le = leValue(apdu[4]); // case 2
        } else if (rest > 1) {
            int lc = apdu[4] & 0xFF;
            if (lc == 0) {
                // Lc = 00 introduces an extended APDU; short APDUs only.
                throw new MalformedApduException("extended APDUs not supported", SW_WRONG_LENGTH);
            }
            if (rest == 1 + lc) {
                data = Arrays.copyOfRange(apdu, 5, 5 + lc); // case 3
            } else if (rest == 2 + lc) {
                data = Arrays.copyOfRange(apdu, 5, 5 + lc); // case 4
                le = leValue(apdu[5 + lc]);
            } else {
                throw new MalformedApduException("Lc does not match APDU length", SW_WRONG_LENGTH);
            }
        }
        return new Command(cla, ins, p1, p2, data, le);
    }

    /** True if {@code cmd} selects the OffGridTap application. */
    public static boolean isSelect(Command cmd) {
        return cmd.cla == CLA_ISO && cmd.ins == INS_SELECT && cmd.p1 == 0x04
                && Arrays.equals(cmd.data, AID);
    }

    // ---- answers ----

    public static byte[] response(int statusWord) {
        return response(new byte[0], statusWord);
    }

    public static byte[] response(byte[] data, int statusWord) {
        if (data.length > MAX_RESPONSE_DATA) {
            throw new IllegalArgumentException("response data above " + MAX_RESPONSE_DATA + " bytes");
        }
        byte[] out = Arrays.copyOf(data, data.length + 2);
        out[data.length] = (byte) (statusWord >>> 8);
        out[data.length + 1] = (byte) statusWord;
        return out;
    }

    /** Status word of an answer, or -1 if it has none. */
    public static int statusWord(byte[] response) {
        if (response == null || response.length < 2) {
            return -1;
        }
        return ((response[response.length - 2] & 0xFF) << 8) | (response[response.length - 1] & 0xFF);
    }

    /** Data part of an answer (everything before the status word). */
    public static byte[] responseData(byte[] response) {
        if (response == null || response.length < 2) {
            return new byte[0];
        }
        return Arrays.copyOf(response, response.length - 2);
    }

    private static int leValue(byte b) {
        int v = b & 0xFF;
        return v == 0 ? 256 : v;
    }

    private static void checkKindAndIndex(int kind, int index) {
        if (kind != KIND_REQUEST && kind != KIND_BUNDLE && kind != KIND_ACCEPTANCE) {
            throw new IllegalArgumentException("unknown kind " + kind);
        }
        if (index < 0 || index > 255) {
            throw new IllegalArgumentException("chunk index must be 0..255");
        }
    }
}
