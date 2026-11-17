package com.offgridtap.phone;

import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.nfc.Apdu;
import com.offgridtap.protocol.nfc.Chunks;
import com.offgridtap.protocol.verify.Reason;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * The merchant phone's reader side of the NFC transport: runs tap 1 and tap 2 against whatever
 * card is in the field. On Android, {@link Transceiver} wraps {@code IsoDep.transceive}.
 */
public final class ReaderSession {

    /** One APDU exchange. Throws when the field drops or the card stops answering. */
    public interface Transceiver {
        byte[] transceive(byte[] command) throws IOException;
    }

    public enum Tap1Outcome {
        /** The customer phone verified the request; it now asks for PIN or biometric. */
        DELIVERED,
        /** The customer phone rejected the request (bad credential, no room, ...). */
        CUSTOMER_REFUSED,
        NOT_OFFGRIDTAP,
        LINK_LOST,
        PROTOCOL_ERROR
    }

    public enum Tap2Outcome {
        /** Accepted, and the customer phone confirmed the acceptance. */
        PAID,
        /** Accepted and recorded, but the customer phone didn't confirm (field dropped, or it
         * rejected the record). The sale is still complete: the merchant holds the claim. The
         * customer re-sends on the next tap and gets the same acceptance. */
        PAID_UNCONFIRMED,
        DECLINED,
        /** The phone has no signed entry waiting (customer hasn't approved yet). */
        NOTHING_WAITING,
        NOT_OFFGRIDTAP,
        LINK_LOST,
        PROTOCOL_ERROR,
        /** The terminal couldn't record the acceptance, so it didn't hand it out. */
        TERMINAL_ERROR
    }

    public static final class Tap2Result {
        public final Tap2Outcome outcome;
        /** Set when {@link Tap2Outcome#DECLINED}. */
        public final Reason reason;
        /** Set when paid. */
        public final Signed acceptance;

        Tap2Result(Tap2Outcome outcome, Reason reason, Signed acceptance) {
            this.outcome = outcome;
            this.reason = reason;
            this.acceptance = acceptance;
        }

        @Override
        public String toString() {
            return reason == null ? outcome.name() : outcome.name() + " " + reason.name();
        }
    }

    private final MerchantTerminal terminal;
    private final int chunkSize;

    public ReaderSession(MerchantTerminal terminal, int chunkSize) {
        this.terminal = terminal;
        this.chunkSize = chunkSize;
    }

    public ReaderSession(MerchantTerminal terminal) {
        this(terminal, Chunks.DEFAULT_CHUNK_SIZE);
    }

    /** Tap 1: delivers the payment request. */
    public Tap1Outcome tap1(Transceiver t, byte[] requestMessage) {
        try {
            byte[] sel = t.transceive(Apdu.select());
            byte[] data = Apdu.responseData(sel);
            if (Apdu.statusWord(sel) != Apdu.SW_OK || data.length < 2 || data[0] != 1) {
                return Tap1Outcome.NOT_OFFGRIDTAP;
            }
            List<byte[]> chunks = Chunks.split(requestMessage, chunkSize);
            for (int i = 0; i < chunks.size(); i++) {
                boolean last = i == chunks.size() - 1;
                int sw = Apdu.statusWord(t.transceive(Apdu.put(Apdu.KIND_REQUEST, i, last, chunks.get(i))));
                if (last) {
                    if (sw == Apdu.SW_OK) {
                        return Tap1Outcome.DELIVERED;
                    }
                    return sw == Apdu.SW_ACCEPTANCE_INVALID ? Tap1Outcome.CUSTOMER_REFUSED : Tap1Outcome.PROTOCOL_ERROR;
                }
                if (sw != Apdu.SW_OK) {
                    return Tap1Outcome.PROTOCOL_ERROR;
                }
            }
            return Tap1Outcome.PROTOCOL_ERROR;
        } catch (IOException e) {
            return Tap1Outcome.LINK_LOST;
        }
    }

    /** Tap 2: pulls the bundle, decides, and pushes the acceptance back. */
    public Tap2Result tap2(Transceiver t) {
        byte[] bundle;
        try {
            byte[] sel = t.transceive(Apdu.select());
            byte[] data = Apdu.responseData(sel);
            if (Apdu.statusWord(sel) != Apdu.SW_OK || data.length < 2 || data[0] != 1) {
                return new Tap2Result(Tap2Outcome.NOT_OFFGRIDTAP, null, null);
            }
            if (data[1] != 2) {
                return new Tap2Result(Tap2Outcome.NOTHING_WAITING, null, null);
            }
            // State 2 carries the request ID (16 bytes). The terminal finds the request from the
            // entry itself, so the ID here is only checked for shape.
            if (data.length != 18) {
                return new Tap2Result(Tap2Outcome.PROTOCOL_ERROR, null, null);
            }
            bundle = pullBundle(t);
            if (bundle == null) {
                return new Tap2Result(Tap2Outcome.PROTOCOL_ERROR, null, null);
            }
        } catch (IOException e) {
            return new Tap2Result(Tap2Outcome.LINK_LOST, null, null);
        }

        PhoneResult<Signed> decision = terminal.handleBundle(bundle);
        if (!decision.isOk()) {
            return decision.error() == PhoneResult.Error.DECLINED
                    ? new Tap2Result(Tap2Outcome.DECLINED, decision.reason(), null)
                    : new Tap2Result(Tap2Outcome.TERMINAL_ERROR, null, null);
        }
        Signed acceptance = decision.value();

        // From here the sale is complete whatever happens on the link.
        try {
            List<byte[]> chunks = Chunks.split(acceptance.encoded(), chunkSize);
            int sw = Apdu.SW_OK;
            for (int i = 0; i < chunks.size(); i++) {
                sw = Apdu.statusWord(t.transceive(
                        Apdu.put(Apdu.KIND_ACCEPTANCE, i, i == chunks.size() - 1, chunks.get(i))));
                if (sw != Apdu.SW_OK) {
                    break;
                }
            }
            return new Tap2Result(sw == Apdu.SW_OK ? Tap2Outcome.PAID : Tap2Outcome.PAID_UNCONFIRMED, null, acceptance);
        } catch (IOException e) {
            return new Tap2Result(Tap2Outcome.PAID_UNCONFIRMED, null, acceptance);
        }
    }

    private static byte[] pullBundle(Transceiver t) throws IOException {
        Chunks.Reassembler r = new Chunks.Reassembler();
        for (int i = 0; i < Chunks.MAX_CHUNKS; i++) {
            byte[] answer = t.transceive(Apdu.get(Apdu.KIND_BUNDLE, i));
            byte[] data = Apdu.responseData(answer);
            if (Apdu.statusWord(answer) != Apdu.SW_OK || data.length < 2) {
                return null;
            }
            byte[] chunk = Arrays.copyOfRange(data, 1, data.length);
            Chunks.Reassembler.Outcome o = r.offer(i, (data[0] & 1) != 0, chunk);
            if (o == Chunks.Reassembler.Outcome.COMPLETE) {
                return r.message();
            }
            if (o != Chunks.Reassembler.Outcome.MORE) {
                return null;
            }
        }
        return null;
    }
}
