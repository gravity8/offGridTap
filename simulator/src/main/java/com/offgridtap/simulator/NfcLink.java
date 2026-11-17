package com.offgridtap.simulator;

import com.offgridtap.phone.CardService;
import com.offgridtap.phone.ReaderSession;
import java.io.IOException;

/**
 * One tap: carries APDUs from the merchant's reader to the customer's card service, with fault
 * injection. Faults are counted per exchange, 0-based, within this tap.
 */
public final class NfcLink implements ReaderSession.Transceiver {

    private final CardService card;
    private final int dropBefore;
    private final int loseAnswerOf;
    private int exchanges;

    private NfcLink(CardService card, int dropBefore, int loseAnswerOf) {
        this.card = card;
        this.dropBefore = dropBefore;
        this.loseAnswerOf = loseAnswerOf;
    }

    /** A clean tap. */
    public static NfcLink clean(CardService card) {
        return new NfcLink(card, -1, -1);
    }

    /** The phones separate before exchange {@code n}: the card never sees it. */
    public static NfcLink dropBefore(CardService card, int n) {
        return new NfcLink(card, n, -1);
    }

    /** Exchange {@code n} reaches the card, but its answer is lost and the field drops. */
    public static NfcLink loseAnswerOf(CardService card, int n) {
        return new NfcLink(card, -1, n);
    }

    @Override
    public byte[] transceive(byte[] command) throws IOException {
        int i = exchanges++;
        if (i == dropBefore) {
            card.deactivate();
            throw new IOException("field lost before exchange " + i);
        }
        byte[] answer = card.process(command);
        if (i == loseAnswerOf) {
            card.deactivate();
            throw new IOException("answer to exchange " + i + " lost");
        }
        return answer;
    }

    /** Exchanges attempted so far in this tap. */
    public int exchanges() {
        return exchanges;
    }

    /** The reader is done with this tap; the customer moves the phone away. */
    public void end() {
        card.deactivate();
    }
}
