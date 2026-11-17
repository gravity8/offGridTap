package com.offgridtap.protocol.nfc;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Splitting a message into NFC chunks and putting it back together.
 *
 * <p>The {@link Reassembler} accepts chunks only in order, treats an identical resend of the
 * latest chunk as a harmless retry, and refuses everything else: a gap, a different chunk at a
 * used index, anything after the last chunk, or a message over {@link #MAX_MESSAGE_BYTES}.
 * Integrity comes later, from strict decoding and signatures over the whole message.
 */
public final class Chunks {

    public static final int MAX_CHUNKS = 256;
    public static final int MAX_MESSAGE_BYTES = 16 * 1024;
    public static final int DEFAULT_CHUNK_SIZE = 255;

    private Chunks() {
    }

    /** Splits {@code message} into chunks of at most {@code chunkSize} bytes. */
    public static List<byte[]> split(byte[] message, int chunkSize) {
        if (chunkSize < 1 || chunkSize > Apdu.MAX_COMMAND_DATA) {
            throw new IllegalArgumentException("chunk size must be 1.." + Apdu.MAX_COMMAND_DATA);
        }
        if (message.length == 0 || message.length > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("message must be 1.." + MAX_MESSAGE_BYTES + " bytes");
        }
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < message.length; i += chunkSize) {
            out.add(Arrays.copyOfRange(message, i, Math.min(message.length, i + chunkSize)));
        }
        if (out.size() > MAX_CHUNKS) {
            throw new IllegalArgumentException("message needs more than " + MAX_CHUNKS + " chunks");
        }
        return out;
    }

    /** GET answer payload: flags byte (bit 0 = last) followed by the chunk. */
    public static byte[] getAnswer(byte[] chunk, boolean last) {
        byte[] out = new byte[chunk.length + 1];
        out[0] = (byte) (last ? 1 : 0);
        System.arraycopy(chunk, 0, out, 1, chunk.length);
        return out;
    }

    /** Reassembles one message. One instance per transfer; start a new one after SELECT. */
    public static final class Reassembler {

        /** Outcome of offering a chunk. */
        public enum Outcome {
            /** Stored; more chunks expected. */
            MORE,
            /** Identical resend of the latest chunk; nothing changed. */
            DUPLICATE,
            /** Last chunk stored; {@link #message()} is ready. */
            COMPLETE,
            /** Gap, conflicting resend, or chunk after the last: restart the transfer. */
            OUT_OF_ORDER,
            /** Over the size limit: restart the transfer. */
            TOO_LARGE,
            /** Empty or oversized chunk. */
            BAD_CHUNK
        }

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private int nextIndex = 0;
        private byte[] latest = null;
        private boolean complete = false;
        private boolean failed = false;

        public Outcome offer(int index, boolean last, byte[] chunk) {
            if (failed) {
                return Outcome.OUT_OF_ORDER;
            }
            if (chunk == null || chunk.length == 0 || chunk.length > Apdu.MAX_COMMAND_DATA) {
                return fail(Outcome.BAD_CHUNK);
            }
            if (latest != null && index == nextIndex - 1) {
                // A retry of the latest chunk is fine; a different chunk at that index is not.
                return Arrays.equals(chunk, latest) && last == complete
                        ? Outcome.DUPLICATE
                        : fail(Outcome.OUT_OF_ORDER);
            }
            if (complete || index != nextIndex || index >= MAX_CHUNKS) {
                return fail(Outcome.OUT_OF_ORDER);
            }
            if (buffer.size() + chunk.length > MAX_MESSAGE_BYTES) {
                return fail(Outcome.TOO_LARGE);
            }
            buffer.write(chunk, 0, chunk.length);
            latest = chunk.clone();
            nextIndex++;
            complete = last;
            return last ? Outcome.COMPLETE : Outcome.MORE;
        }

        public boolean isComplete() {
            return complete && !failed;
        }

        /** The reassembled message; only after {@link Outcome#COMPLETE}. */
        public byte[] message() {
            if (!isComplete()) {
                throw new IllegalStateException("message not complete");
            }
            return buffer.toByteArray();
        }

        private Outcome fail(Outcome outcome) {
            failed = true;
            return outcome;
        }
    }
}
