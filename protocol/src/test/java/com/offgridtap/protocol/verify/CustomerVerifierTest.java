package com.offgridtap.protocol.verify;

import static com.offgridtap.protocol.verify.Fixture.LIMIT;
import static com.offgridtap.protocol.verify.Fixture.MERCHANT;
import static com.offgridtap.protocol.verify.Fixture.NONCE;
import static com.offgridtap.protocol.verify.Fixture.NOW;
import static com.offgridtap.protocol.verify.Fixture.OTHER_POS;
import static com.offgridtap.protocol.verify.Fixture.POS;
import static com.offgridtap.protocol.verify.Fixture.REQUEST_AMOUNT;
import static com.offgridtap.protocol.verify.Fixture.REQUEST_ID;
import static com.offgridtap.protocol.verify.Fixture.sign;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class CustomerVerifierTest {

    private final Fixture f = new Fixture();

    private Result<CustomerVerifier.VerifiedRequest> tap1(Signed credential, Signed request, Long now,
            long room, long nextEntryNo) {
        return CustomerVerifier.verifyRequest(PaymentBundle.encodeRequest(credential, request), f.trusted,
                now, room, nextEntryNo, Fixture.N);
    }

    // ---- tap 1 ----

    @Test
    void genuineRequestIsShownToTheCustomer() {
        Result<CustomerVerifier.VerifiedRequest> r = tap1(f.credential, f.request, NOW, LIMIT, 1);
        assertTrue(r.isOk(), r.toString());
        assertEquals("Mama Put", new String(r.value().credential().displayName(), StandardCharsets.UTF_8));
        assertEquals(REQUEST_AMOUNT, r.value().request().amount());
    }

    @Test
    void garbageIsMalformed() {
        assertEquals(Reason.MALFORMED, CustomerVerifier.verifyRequest(new byte[] {0}, f.trusted, NOW, LIMIT, 1,
                Fixture.N).reason());
    }

    // A fake "merchant" nearby can't make the phone show a trusted name.
    @Test
    void credentialNotFromOffGridTapIsDeclined() {
        Signed fake = sign(Fixture.newKeyPair(), f.credential.body());
        assertEquals(Reason.CREDENTIAL_SIGNATURE, tap1(fake, f.request, NOW, LIMIT, 1).reason());
    }

    @Test
    void credentialSignedWithBatchKeyIsDeclined() {
        byte[] body = MerchantCredential.body(MERCHANT, POS, Fixture.pub(f.pos), new byte[] {'X'}, Fixture.T0,
                Fixture.T0 + 86_400, Fixture.BATCH_KEY_ID);
        assertEquals(Reason.CREDENTIAL_SIGNATURE, tap1(sign(f.batchIssuer, body), f.request, NOW, LIMIT, 1).reason());
    }

    // Customer phones have no merchant block list; expiry is how a revoked merchant stops working.
    @Test
    void expiredCredentialIsDeclined() {
        long expiry = Fixture.T0 + MerchantCredential.MAX_LIFETIME_SECONDS;
        assertEquals(Reason.CREDENTIAL_EXPIRED, tap1(f.credential, f.request, expiry, LIMIT, 1).reason());
    }

    @Test
    void noTrustedTimeIsDeclined() {
        assertEquals(Reason.NO_TRUSTED_TIME, tap1(f.credential, f.request, null, LIMIT, 1).reason());
    }

    @Test
    void requestNotSignedByThePosIsDeclined() {
        Signed forged = sign(Fixture.newKeyPair(), f.request.body());
        assertEquals(Reason.REQUEST_SIGNATURE, tap1(f.credential, forged, NOW, LIMIT, 1).reason());
    }

    @Test
    void requestForAnotherPosIsDeclined() {
        Signed other = sign(f.pos, PaymentRequest.body(MERCHANT, OTHER_POS, REQUEST_ID, REQUEST_AMOUNT, NONCE, NOW));
        assertEquals(Reason.REQUEST_MISMATCH, tap1(f.credential, other, NOW, LIMIT, 1).reason());
    }

    @Test
    void amountAboveRemainingRoomIsDeclined() {
        assertEquals(Reason.INSUFFICIENT_ROOM, tap1(f.credential, f.request, NOW, REQUEST_AMOUNT - 1, 1).reason());
    }

    @Test
    void onlyTheCloseKeyLeftIsDeclined() {
        assertEquals(Reason.NO_PAY_KEY_LEFT, tap1(f.credential, f.request, NOW, LIMIT, Fixture.N).reason());
        assertTrue(tap1(f.credential, f.request, NOW, LIMIT, Fixture.N - 1).isOk());
    }

    // ---- acceptance ----

    private MerchantCredential credential() {
        try {
            return MerchantCredential.decode(f.credential);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void genuineAcceptanceMarksEntryAccepted() {
        Signed entry = f.validLog(f.cert).get(1);
        Result<AcceptanceRecord> r = CustomerVerifier.verifyAcceptance(
                f.acceptance(f.pos, entry, 2).encoded(), credential(), entry);
        assertTrue(r.isOk(), r.toString());
        assertNull(r.reason());
    }

    // Garbage or a forged reply must leave the entry PENDING, so it is voided next time.
    @Test
    void acceptanceNotFromThatPosIsDeclined() {
        Signed entry = f.validLog(f.cert).get(1);
        Signed forged = f.acceptance(Fixture.newKeyPair(), entry, 2);
        assertEquals(Reason.ACCEPTANCE_SIGNATURE,
                CustomerVerifier.verifyAcceptance(forged.encoded(), credential(), entry).reason());
    }

    @Test
    void acceptanceOfAnotherEntryIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed forEntry1 = f.acceptance(f.pos, log.get(0), 2); // hash of entry 1, number 2
        assertEquals(Reason.ACCEPTANCE_MISMATCH,
                CustomerVerifier.verifyAcceptance(forEntry1.encoded(), credential(), log.get(1)).reason());
        Signed wrongNumber = f.acceptance(f.pos, log.get(1), 3);
        assertEquals(Reason.ACCEPTANCE_MISMATCH,
                CustomerVerifier.verifyAcceptance(wrongNumber.encoded(), credential(), log.get(1)).reason());
        Signed wrongBatch = sign(f.pos, AcceptanceRecord.body(log.get(1).hash(), Fixture.id(0x66), 2, MERCHANT,
                POS, NOW, Fixture.SYNC_SEQ));
        assertEquals(Reason.ACCEPTANCE_MISMATCH,
                CustomerVerifier.verifyAcceptance(wrongBatch.encoded(), credential(), log.get(1)).reason());
    }

    @Test
    void garbageAcceptanceIsMalformed() {
        Signed entry = f.validLog(f.cert).get(1);
        assertEquals(Reason.MALFORMED,
                CustomerVerifier.verifyAcceptance(new byte[] {(byte) 0x82}, credential(), entry).reason());
    }

    // ---- trusted time ----

    @Test
    void trustedTimeAddsMonotonicElapsedToServerTime() {
        assertEquals(Long.valueOf(NOW + 90), TrustedTime.now(NOW, 1_000, 7, 91_000, 7));
    }

    // Setting the wall clock back can't help: it isn't an input. A reboot resets the monotonic
    // clock, so there is no trusted time until the next sync.
    @Test
    void rebootMeansNoTrustedTime() {
        assertNull(TrustedTime.now(NOW, 1_000_000, 7, 5_000_000, 8), "boot count changed");
        assertNull(TrustedTime.now(NOW, 1_000_000, 7, 500, 7), "monotonic clock went backwards");
    }
}
