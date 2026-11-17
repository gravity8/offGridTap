package com.offgridtap.phone;

import com.offgridtap.protocol.nfc.Apdu;
import com.offgridtap.protocol.nfc.Chunks;
import java.util.List;

/**
 * The customer phone's card side of the NFC transport (docs/protocol.md, "NFC transport"). On
 * Android, {@code HostApduService.processCommandApdu} calls {@link #process} and
 * {@code onDeactivated} calls {@link #deactivate}.
 *
 * <p>Every input is answered with a status word; nothing a reader sends can throw out of here.
 * Keep this fast: signing never happens inside a tap (it happens between taps, after the PIN).
 */
public final class CardService {

    private final CustomerWallet wallet;

    private boolean selected;
    private Chunks.Reassembler requestChunks;
    private Chunks.Reassembler acceptanceChunks;
    private Integer requestResult;
    private Integer acceptanceResult;
    private List<byte[]> bundleChunks;

    public CardService(CustomerWallet wallet) {
        this.wallet = wallet;
    }

    /** The field dropped or another app was selected: forget the session. */
    public synchronized void deactivate() {
        selected = false;
        requestChunks = null;
        acceptanceChunks = null;
        requestResult = null;
        acceptanceResult = null;
        bundleChunks = null;
    }

    public synchronized byte[] process(byte[] apdu) {
        Apdu.Command c;
        try {
            c = Apdu.parse(apdu);
        } catch (Apdu.MalformedApduException e) {
            return Apdu.response(e.statusWord);
        }
        if (Apdu.isSelect(c)) {
            deactivate();
            selected = true;
            byte[] requestId = wallet.waitingRequestId();
            if (requestId == null) {
                return Apdu.response(new byte[] {1, 1}, Apdu.SW_OK);
            }
            byte[] data = new byte[2 + requestId.length];
            data[0] = 1;
            data[1] = 2;
            System.arraycopy(requestId, 0, data, 2, requestId.length);
            return Apdu.response(data, Apdu.SW_OK);
        }
        if (c.cla != Apdu.CLA_PROPRIETARY) {
            return Apdu.response(Apdu.SW_UNKNOWN_CLA);
        }
        if (!selected) {
            return Apdu.response(Apdu.SW_WRONG_STATE);
        }
        switch (c.ins) {
            case Apdu.INS_PUT:
                return put(c);
            case Apdu.INS_GET:
                return get(c);
            default:
                return Apdu.response(Apdu.SW_UNKNOWN_INS);
        }
    }

    private byte[] put(Apdu.Command c) {
        int kind = c.p1 & ~Apdu.LAST_CHUNK;
        boolean last = (c.p1 & Apdu.LAST_CHUNK) != 0;
        byte[] data = c.data();
        if (data.length == 0) {
            return Apdu.response(Apdu.SW_WRONG_LENGTH);
        }
        if (kind == Apdu.KIND_REQUEST) {
            if (requestChunks == null) {
                requestChunks = new Chunks.Reassembler();
            }
            Chunks.Reassembler.Outcome o = requestChunks.offer(c.p2, last, data);
            if (o == Chunks.Reassembler.Outcome.COMPLETE) {
                requestResult = wallet.receiveRequest(requestChunks.message()).isOk()
                        ? Apdu.SW_OK : Apdu.SW_ACCEPTANCE_INVALID;
                return Apdu.response(requestResult);
            }
            return answer(o, requestResult);
        }
        if (kind == Apdu.KIND_ACCEPTANCE) {
            if (acceptanceChunks == null) {
                acceptanceChunks = new Chunks.Reassembler();
            }
            Chunks.Reassembler.Outcome o = acceptanceChunks.offer(c.p2, last, data);
            if (o == Chunks.Reassembler.Outcome.COMPLETE) {
                acceptanceResult = wallet.receiveAcceptance(acceptanceChunks.message()).isOk()
                        ? Apdu.SW_OK : Apdu.SW_ACCEPTANCE_INVALID;
                return Apdu.response(acceptanceResult);
            }
            return answer(o, acceptanceResult);
        }
        return Apdu.response(Apdu.SW_BAD_P1_P2);
    }

    /** Answers a non-completing chunk. A retried last chunk gets the same answer as before. */
    private static byte[] answer(Chunks.Reassembler.Outcome o, Integer finalResult) {
        switch (o) {
            case MORE:
                return Apdu.response(Apdu.SW_OK);
            case DUPLICATE:
                return Apdu.response(finalResult != null ? finalResult : Apdu.SW_OK);
            case TOO_LARGE:
                return Apdu.response(Apdu.SW_TOO_LARGE);
            case BAD_CHUNK:
                return Apdu.response(Apdu.SW_WRONG_LENGTH);
            default:
                return Apdu.response(Apdu.SW_WRONG_STATE);
        }
    }

    private byte[] get(Apdu.Command c) {
        if (c.p1 != Apdu.KIND_BUNDLE) {
            return Apdu.response(Apdu.SW_BAD_P1_P2);
        }
        if (bundleChunks == null) {
            byte[] bundle = wallet.tap2Bundle();
            if (bundle == null) {
                return Apdu.response(Apdu.SW_WRONG_STATE);
            }
            bundleChunks = Chunks.split(bundle, Chunks.DEFAULT_CHUNK_SIZE);
        }
        if (c.p2 >= bundleChunks.size()) {
            return Apdu.response(Apdu.SW_BAD_P1_P2);
        }
        boolean last = c.p2 == bundleChunks.size() - 1;
        return Apdu.response(Chunks.getAnswer(bundleChunks.get(c.p2), last), Apdu.SW_OK);
    }
}
