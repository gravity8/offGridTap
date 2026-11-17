package com.offgridtap.protocol.nfc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.nfc.Chunks.Reassembler;
import com.offgridtap.protocol.nfc.Chunks.Reassembler.Outcome;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NfcTransportTest {

    private static byte[] message(int size) {
        byte[] m = new byte[size];
        new Random(size).nextBytes(m);
        return m;
    }

    // ---- APDU bytes: these are the wire contract the Android SDKs must match ----

    @Test
    void selectIsTheExactIsoCommand() {
        assertArrayEquals(new byte[] {0x00, (byte) 0xA4, 0x04, 0x00, 0x05,
                (byte) 0xF0, 0x4F, 0x47, 0x54, 0x01, 0x00}, Apdu.select());
    }

    @Test
    void putAndGetEncodeKindLastFlagAndIndex() throws Exception {
        byte[] put = Apdu.put(Apdu.KIND_ACCEPTANCE, 3, true, new byte[] {9, 8});
        assertArrayEquals(new byte[] {(byte) 0x80, 0x20, (byte) 0x83, 0x03, 0x02, 9, 8}, put);
        assertArrayEquals(new byte[] {(byte) 0x80, 0x30, 0x02, 0x07, 0x00}, Apdu.get(Apdu.KIND_BUNDLE, 7));

        Apdu.Command c = Apdu.parse(put);
        assertEquals(0x80, c.cla);
        assertEquals(Apdu.INS_PUT, c.ins);
        assertEquals(0x83, c.p1);
        assertEquals(3, c.p2);
        assertArrayEquals(new byte[] {9, 8}, c.data());
        assertEquals(-1, c.le);
    }

    @Test
    void parsesAllFourShortApduCases() throws Exception {
        assertEquals(-1, Apdu.parse(new byte[] {(byte) 0x80, 0x30, 1, 0}).le);
        assertEquals(256, Apdu.parse(new byte[] {(byte) 0x80, 0x30, 1, 0, 0}).le);
        assertArrayEquals(new byte[] {7}, Apdu.parse(new byte[] {(byte) 0x80, 0x20, 1, 0, 1, 7}).data());
        Apdu.Command case4 = Apdu.parse(Apdu.select());
        assertTrue(Apdu.isSelect(case4));
        assertEquals(256, case4.le);
    }

    // Input comes from whatever is held near the phone: malformed APDUs get a status word,
    // never an exception that crashes the card service.
    @Test
    void rejectsMalformedApdus() {
        assertThrows(Apdu.MalformedApduException.class, () -> Apdu.parse(new byte[] {0, 1, 2}));
        assertThrows(Apdu.MalformedApduException.class, () -> Apdu.parse(new byte[] {(byte) 0x80, 0x20, 1, 0, 5, 1, 2}),
                "Lc larger than data");
        assertThrows(Apdu.MalformedApduException.class, () -> Apdu.parse(new byte[] {(byte) 0x80, 0x20, 1, 0, 1, 7, 0, 0}),
                "trailing bytes");
        assertThrows(Apdu.MalformedApduException.class, () -> Apdu.parse(new byte[] {(byte) 0x80, 0x20, 1, 0, 0, 0, 1, 7}),
                "extended APDU");
    }

    @Test
    void otherAidIsNotOurSelect() throws Exception {
        byte[] other = Apdu.select();
        other[9] = 0x02; // transport version 2
        assertFalse(Apdu.isSelect(Apdu.parse(other)));
    }

    @Test
    void statusWordsRoundTrip() {
        byte[] r = Apdu.response(new byte[] {1, 2}, Apdu.SW_WRONG_STATE);
        assertEquals(Apdu.SW_WRONG_STATE, Apdu.statusWord(r));
        assertArrayEquals(new byte[] {1, 2}, Apdu.responseData(r));
        assertArrayEquals(new byte[] {(byte) 0x90, 0x00}, Apdu.response(Apdu.SW_OK));
    }

    // ---- chunking ----

    // A 10-entry log plus its certificate is a few KB; every size must survive the round trip,
    // including exact multiples of the chunk size.
    @ParameterizedTest
    @ValueSource(ints = {1, 254, 255, 256, 510, 511, 4000, Chunks.MAX_MESSAGE_BYTES})
    void splitThenReassembleGivesTheSameBytes(int size) {
        byte[] m = message(size);
        List<byte[]> chunks = Chunks.split(m, Chunks.DEFAULT_CHUNK_SIZE);
        Reassembler r = new Reassembler();
        for (int i = 0; i < chunks.size(); i++) {
            boolean last = i == chunks.size() - 1;
            assertEquals(last ? Outcome.COMPLETE : Outcome.MORE, r.offer(i, last, chunks.get(i)));
        }
        assertArrayEquals(m, r.message());
    }

    @Test
    void smallerChunkSizeWorksForPickyReaders() {
        byte[] m = message(1000);
        List<byte[]> chunks = Chunks.split(m, 64);
        assertEquals(16, chunks.size());
        Reassembler r = new Reassembler();
        for (int i = 0; i < chunks.size(); i++) {
            r.offer(i, i == chunks.size() - 1, chunks.get(i));
        }
        assertArrayEquals(m, r.message());
    }

    // A reader that lost the card's answer resends the same chunk; that must not duplicate data.
    @Test
    void identicalResendIsAHarmlessRetry() {
        byte[] m = message(600);
        List<byte[]> c = Chunks.split(m, 255);
        Reassembler r = new Reassembler();
        assertEquals(Outcome.MORE, r.offer(0, false, c.get(0)));
        assertEquals(Outcome.DUPLICATE, r.offer(0, false, c.get(0)));
        assertEquals(Outcome.MORE, r.offer(1, false, c.get(1)));
        assertEquals(Outcome.COMPLETE, r.offer(2, true, c.get(2)));
        assertEquals(Outcome.DUPLICATE, r.offer(2, true, c.get(2)));
        assertArrayEquals(m, r.message());
    }

    // Swapping in different bytes mid-transfer would splice two messages together.
    @Test
    void differentChunkAtAUsedIndexAbortsTheTransfer() {
        Reassembler r = new Reassembler();
        r.offer(0, false, new byte[] {1});
        assertEquals(Outcome.OUT_OF_ORDER, r.offer(0, false, new byte[] {2}));
        assertEquals(Outcome.OUT_OF_ORDER, r.offer(1, true, new byte[] {3}), "stays failed");
        assertFalse(r.isComplete());
    }

    @Test
    void gapsAndChunksAfterTheLastAreRefused() {
        Reassembler gap = new Reassembler();
        gap.offer(0, false, new byte[] {1});
        assertEquals(Outcome.OUT_OF_ORDER, gap.offer(2, false, new byte[] {3}));

        Reassembler startsLate = new Reassembler();
        assertEquals(Outcome.OUT_OF_ORDER, startsLate.offer(1, false, new byte[] {1}));

        Reassembler afterLast = new Reassembler();
        afterLast.offer(0, true, new byte[] {1});
        assertEquals(Outcome.OUT_OF_ORDER, afterLast.offer(1, true, new byte[] {2}));
    }

    @Test
    void lastFlagMustMatchOnRetry() {
        Reassembler r = new Reassembler();
        r.offer(0, false, new byte[] {1});
        assertEquals(Outcome.OUT_OF_ORDER, r.offer(0, true, new byte[] {1}));
    }

    // A hostile reader must not make the card buffer unbounded data.
    @Test
    void messagesOverTheLimitAreRefused() {
        Reassembler r = new Reassembler();
        byte[] chunk = message(255);
        Outcome last = null;
        for (int i = 0; i < Chunks.MAX_CHUNKS; i++) {
            last = r.offer(i, false, chunk);
            if (last != Outcome.MORE) {
                break;
            }
        }
        assertEquals(Outcome.TOO_LARGE, last);
        assertThrows(IllegalArgumentException.class, () -> Chunks.split(new byte[Chunks.MAX_MESSAGE_BYTES + 1], 255));
    }

    @Test
    void emptyChunksAreRefused() {
        assertEquals(Outcome.BAD_CHUNK, new Reassembler().offer(0, true, new byte[0]));
    }

    @Test
    void getAnswerCarriesTheLastFlag() {
        assertArrayEquals(new byte[] {1, 5, 6}, Chunks.getAnswer(new byte[] {5, 6}, true));
        assertArrayEquals(new byte[] {0, 5}, Chunks.getAnswer(new byte[] {5}, false));
        assertTrue(Chunks.getAnswer(new byte[255], true).length <= Apdu.MAX_RESPONSE_DATA);
    }
}
