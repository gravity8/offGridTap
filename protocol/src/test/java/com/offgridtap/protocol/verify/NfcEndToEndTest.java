package com.offgridtap.protocol.verify;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.nfc.Apdu;
import com.offgridtap.protocol.nfc.Chunks;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A full tap 2 at the byte level: the merchant pulls a real bundle in GET chunks, verifies it,
 * and pushes the acceptance back in PUT chunks, which the customer verifies.
 */
class NfcEndToEndTest {

    private final Fixture f = new Fixture();

    @Test
    void bundleCrossesNfcAndIsAcceptedThenAcceptanceComesBack() throws Exception {
        // A long log: 4 earlier payments (the most a 5-key batch allows before the request).
        List<Signed> log = new ArrayList<>();
        byte[] prev = f.cert.hash();
        long total = 0;
        for (int no = 1; no < Fixture.N - 1; no++) {
            total += 1_000;
            Signed e = f.pay(no, prev, 1_000, total, new long[0], Fixture.OTHER_MERCHANT, Fixture.OTHER_POS,
                    Fixture.id(0x50 + no), Fixture.id(0x60 + no));
            log.add(e);
            prev = e.hash();
        }
        Signed entryJ = f.payForRequest(Fixture.N - 1, prev, total + Fixture.REQUEST_AMOUNT, new long[0]);
        log.add(entryJ);
        byte[] bundle = PaymentBundle.encode(f.cert, f.stamp, log);
        assertTrue(bundle.length > 255, "must need several chunks");

        // Card side: answers GET with flags + chunk. Reader side: reassembles.
        List<byte[]> cardChunks = Chunks.split(bundle, Chunks.DEFAULT_CHUNK_SIZE);
        Chunks.Reassembler reader = new Chunks.Reassembler();
        for (int i = 0; ; i++) {
            Apdu.Command get = Apdu.parse(Apdu.get(Apdu.KIND_BUNDLE, i));
            boolean last = get.p2 == cardChunks.size() - 1;
            byte[] answer = Apdu.response(Chunks.getAnswer(cardChunks.get(get.p2), last), Apdu.SW_OK);
            assertEquals(Apdu.SW_OK, Apdu.statusWord(answer));
            byte[] data = Apdu.responseData(answer);
            boolean flagLast = (data[0] & 1) != 0;
            byte[] chunk = new byte[data.length - 1];
            System.arraycopy(data, 1, chunk, 0, chunk.length);
            if (reader.offer(i, flagLast, chunk) == Chunks.Reassembler.Outcome.COMPLETE) {
                break;
            }
        }
        assertArrayEquals(bundle, reader.message());

        Result<MerchantVerifier.Decision> decision = MerchantVerifier.verify(reader.message(), f.ctx().build());
        assertTrue(decision.isOk(), decision.toString());

        // Merchant signs the acceptance and PUTs it back; the card reassembles and verifies it.
        Signed acceptance = f.acceptance(f.pos, decision.value().entry().envelope(), Fixture.N - 1);
        List<byte[]> putChunks = Chunks.split(acceptance.encoded(), Chunks.DEFAULT_CHUNK_SIZE);
        Chunks.Reassembler card = new Chunks.Reassembler();
        for (int i = 0; i < putChunks.size(); i++) {
            Apdu.Command put = Apdu.parse(Apdu.put(Apdu.KIND_ACCEPTANCE, i, i == putChunks.size() - 1, putChunks.get(i)));
            card.offer(put.p2, (put.p1 & Apdu.LAST_CHUNK) != 0, put.data());
        }
        Result<?> accepted = CustomerVerifier.verifyAcceptance(card.message(),
                com.offgridtap.protocol.message.MerchantCredential.decode(f.credential), entryJ);
        assertTrue(accepted.isOk(), accepted.toString());
    }
}
