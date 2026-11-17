package com.offgridtap.protocol.verify;

import static com.offgridtap.protocol.verify.Fixture.BATCH;
import static com.offgridtap.protocol.verify.Fixture.BATCH_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.EARLIER_AMOUNT;
import static com.offgridtap.protocol.verify.Fixture.LIMIT;
import static com.offgridtap.protocol.verify.Fixture.MERCHANT;
import static com.offgridtap.protocol.verify.Fixture.MERCHANT_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.NONCE;
import static com.offgridtap.protocol.verify.Fixture.NOW;
import static com.offgridtap.protocol.verify.Fixture.OTHER_MERCHANT;
import static com.offgridtap.protocol.verify.Fixture.OTHER_POS;
import static com.offgridtap.protocol.verify.Fixture.POS;
import static com.offgridtap.protocol.verify.Fixture.REQUEST_AMOUNT;
import static com.offgridtap.protocol.verify.Fixture.REQUEST_ID;
import static com.offgridtap.protocol.verify.Fixture.STAMP_KEY_ID;
import static com.offgridtap.protocol.verify.Fixture.bundle;
import static com.offgridtap.protocol.verify.Fixture.id;
import static com.offgridtap.protocol.verify.Fixture.pub;
import static com.offgridtap.protocol.verify.Fixture.sign;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.protocol.crypto.TrustedKeys;
import com.offgridtap.protocol.crypto.TrustedKeys.Purpose;
import com.offgridtap.protocol.message.FreshnessStamp;
import com.offgridtap.protocol.message.Signed;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * One test per decline case in docs/protocol.md (and Final Solution Design, "Protocol tests").
 * Each breaks exactly one thing in an otherwise valid payment and expects that check's reason,
 * so a check that silently stops working fails its own test.
 */
class MerchantVerifierTest {

    private final Fixture f = new Fixture();

    private Result<MerchantVerifier.Decision> verify(byte[] bundle, Fixture.Ctx ctx) {
        return MerchantVerifier.verify(bundle, ctx.build());
    }

    private void assertDeclined(Reason expected, byte[] bundle, Fixture.Ctx ctx) {
        Result<MerchantVerifier.Decision> r = verify(bundle, ctx);
        assertFalse(r.isOk(), "expected decline " + expected);
        assertEquals(expected, r.reason());
    }

    private void assertDeclined(Reason expected, byte[] bundle) {
        assertDeclined(expected, bundle, f.ctx());
    }

    @Test
    void validPaymentIsAccepted() {
        Result<MerchantVerifier.Decision> r = verify(f.validBundle(), f.ctx());
        assertTrue(r.isOk(), r.toString());
        assertFalse(r.value().isResend());
        assertEquals(2, r.value().entry().entryNo());
        assertEquals(REQUEST_AMOUNT, r.value().entry().amount());
    }

    @Test
    void garbageIsMalformed() {
        assertDeclined(Reason.MALFORMED, new byte[] {1, 2, 3});
    }

    // ---- 1. certificate ----

    @Test
    void certificateFromUnknownKeyIsDeclined() {
        Signed forged = f.certSignedBy(Fixture.newKeyPair(), BATCH_KEY_ID, BATCH);
        assertDeclined(Reason.CERT_SIGNATURE, bundle(forged, f.stamp, f.validLog(forged)));
    }

    // Separate keys per job: a leaked stamp key must not be able to mint batches.
    @Test
    void certificateSignedWithStampKeyIsDeclined() {
        Signed wrongPurpose = f.certSignedBy(f.stampIssuer, STAMP_KEY_ID, BATCH);
        assertDeclined(Reason.CERT_SIGNATURE, bundle(wrongPurpose, f.stamp, f.validLog(wrongPurpose)));
    }

    @Test
    void certificateFromRevokedKeyIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.keys = TrustedKeys.builder()
                .addRevoked(BATCH_KEY_ID, pub(f.batchIssuer), Purpose.BATCH)
                .add(STAMP_KEY_ID, pub(f.stampIssuer), Purpose.STAMP)
                .build();
        assertDeclined(Reason.CERT_SIGNATURE, f.validBundle(), ctx);
    }

    @Test
    void sandboxKeysDoNotVerifyProduction() {
        Fixture.Ctx ctx = f.ctx();
        ctx.keys = new Fixture().trusted; // another environment's keys
        assertDeclined(Reason.CERT_SIGNATURE, f.validBundle(), ctx);
    }

    // ---- 2. time ----

    @Test
    void noTrustedTimeIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.now = null;
        assertDeclined(Reason.NO_TRUSTED_TIME, f.validBundle(), ctx);
    }

    @Test
    void merchantPastSyncWindowIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.lastSyncAt = NOW - MerchantVerifier.SYNC_MAX_AGE_SECONDS - 1;
        assertDeclined(Reason.MERCHANT_NOT_SYNCED, f.validBundle(), ctx);
    }

    @Test
    void expiredBatchIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.now = Fixture.T0 + 7 * 86_400;
        ctx.lastSyncAt = ctx.now - 60;
        assertDeclined(Reason.BATCH_EXPIRED, f.validBundle(), ctx);
    }

    @Test
    void stampForAnotherBatchIsDeclined() {
        Signed other = sign(f.stampIssuer, FreshnessStamp.body(id(0x99), NOW - 3600, STAMP_KEY_ID));
        assertDeclined(Reason.STAMP_WRONG_BATCH, bundle(f.cert, other, f.validLog(f.cert)));
    }

    @Test
    void stampSignedWithBatchKeyIsDeclined() {
        Signed wrongKey = sign(f.batchIssuer, FreshnessStamp.body(BATCH, NOW - 3600, BATCH_KEY_ID));
        assertDeclined(Reason.STAMP_SIGNATURE, bundle(f.cert, wrongKey, f.validLog(f.cert)));
    }

    @Test
    void stampOlderThan48HoursIsDeclined() {
        Signed old = sign(f.stampIssuer, FreshnessStamp.body(BATCH,
                NOW - MerchantVerifier.STAMP_MAX_AGE_SECONDS - 1, STAMP_KEY_ID));
        assertDeclined(Reason.STAMP_STALE, bundle(f.cert, old, f.validLog(f.cert)));
    }

    // ---- 3. block list ----

    @Test
    void blockedCustomerOrBatchIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.blocked = true;
        assertDeclined(Reason.BLOCKED, f.validBundle(), ctx);
    }

    // ---- 4. numbering ----

    @Test
    void gapInNumberingIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed e3 = f.payForRequest(3, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0]);
        assertDeclined(Reason.ENTRY_NUMBERING, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e3)));
    }

    @Test
    void moreEntriesThanKeysIsDeclined() {
        List<Signed> log = new ArrayList<>(f.validLog(f.cert));
        for (int i = 0; i < Fixture.N; i++) {
            log.add(log.get(0));
        }
        assertDeclined(Reason.ENTRY_NUMBERING, bundle(f.cert, f.stamp, log));
    }

    // The last key is kept back so the phone can always CLOSE and release the hold.
    @Test
    void paymentUsingTheCloseKeyIsDeclined() {
        List<Signed> log = new ArrayList<>();
        byte[] prev = f.cert.hash();
        long total = 0;
        for (int no = 1; no < Fixture.N; no++) {
            total += 1_000;
            Signed e = f.pay(no, prev, 1_000, total, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x50 + no), id(0x60 + no));
            log.add(e);
            prev = e.hash();
        }
        log.add(f.payForRequest(Fixture.N, prev, total + REQUEST_AMOUNT, new long[0]));
        assertDeclined(Reason.PAY_USES_CLOSE_KEY, bundle(f.cert, f.stamp, log));
    }

    @Test
    void entryFromAnotherBatchIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed e2 = f.payWithBatch(2, id(0x77), log.get(0).hash(), REQUEST_AMOUNT,
                EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0], MERCHANT, POS, REQUEST_ID, NONCE);
        assertDeclined(Reason.ENTRY_BATCH_MISMATCH, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e2)));
    }

    // ---- 5. signatures ----

    @Test
    void entrySignedByWrongKeyIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed e2 = sign(f.customerKeys.get(2), log.get(1).body()); // key 3 signing entry 2
        assertDeclined(Reason.ENTRY_SIGNATURE, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e2)));
    }

    // ---- 6. hash chain ----

    @Test
    void brokenHashLinkIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed e2 = f.payForRequest(2, new byte[32], EARLIER_AMOUNT + REQUEST_AMOUNT, new long[0]);
        assertDeclined(Reason.HASH_LINK, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e2)));
    }

    // Hiding an earlier payment means presenting entry 2 without entry 1: entry 2's link to
    // the certificate fails.
    @Test
    void firstEntryNotLinkedToCertificateIsDeclined() {
        Signed e1 = f.payForRequest(1, new byte[32], REQUEST_AMOUNT, new long[0]);
        assertDeclined(Reason.HASH_LINK, bundle(f.cert, f.stamp, Arrays.asList(e1)));
    }

    // ---- 7. close ----

    @Test
    void entryAfterCloseIsDeclined() {
        Signed e1 = f.close(1, f.cert.hash(), 0);
        Signed e2 = f.payForRequest(2, e1.hash(), REQUEST_AMOUNT, new long[0]);
        assertDeclined(Reason.ENTRY_AFTER_CLOSE, bundle(f.cert, f.stamp, Arrays.asList(e1, e2)));
    }

    // ---- 8. amounts and totals ----

    @Test
    void zeroAmountPaymentIsDeclined() {
        Signed e1 = f.pay(1, f.cert.hash(), 0, 0, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        Signed e2 = f.payForRequest(2, e1.hash(), REQUEST_AMOUNT, new long[0]);
        assertDeclined(Reason.AMOUNT_INVALID, bundle(f.cert, f.stamp, Arrays.asList(e1, e2)));
    }

    // A total that falls would let the customer "refund" themselves room.
    @Test
    void runningTotalThatDoesNotAddUpIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed e2 = f.payForRequest(2, log.get(0).hash(), REQUEST_AMOUNT, new long[0]); // ignores entry 1
        assertDeclined(Reason.RUNNING_TOTAL_MISMATCH, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e2)));
    }

    // ---- 9. cap ----

    @Test
    void totalAboveLimitIsDeclined() {
        long big = LIMIT - REQUEST_AMOUNT + 1;
        Signed e1 = f.pay(1, f.cert.hash(), big, big, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        Signed e2 = f.payForRequest(2, e1.hash(), big + REQUEST_AMOUNT, new long[0]);
        assertDeclined(Reason.OVER_LIMIT, bundle(f.cert, f.stamp, Arrays.asList(e1, e2)));
    }

    @Test
    void totalExactlyAtLimitIsAccepted() {
        long rest = LIMIT - REQUEST_AMOUNT;
        Signed e1 = f.pay(1, f.cert.hash(), rest, rest, new long[0], OTHER_MERCHANT, OTHER_POS, id(0x40), id(0x41));
        Signed e2 = f.payForRequest(2, e1.hash(), LIMIT, new long[0]);
        assertTrue(verify(bundle(f.cert, f.stamp, Arrays.asList(e1, e2)), f.ctx()).isOk());
    }

    // ---- 10. void list ----

    @Test
    void voidingAnEarlierEntryIsAccepted() {
        List<Signed> log = f.validLog(f.cert);
        Signed e2 = f.payForRequest(2, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {1});
        assertTrue(verify(bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e2)), f.ctx()).isOk());
    }

    @Test
    void voidListNamingItselfOrLaterIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed e2 = f.payForRequest(2, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {2});
        assertDeclined(Reason.VOID_LIST_INVALID, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), e2)));
    }

    @Test
    void voidListWithDuplicatesOrZeroIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Signed dup = f.payForRequest(2, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {1, 1});
        assertDeclined(Reason.VOID_LIST_INVALID, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), dup)));
        Signed zero = f.payForRequest(2, log.get(0).hash(), EARLIER_AMOUNT + REQUEST_AMOUNT, new long[] {0});
        assertDeclined(Reason.VOID_LIST_INVALID, bundle(f.cert, f.stamp, Arrays.asList(log.get(0), zero)));
    }

    // ---- 11. this request, exactly ----

    @Test
    void closeAsLastEntryIsNotAPayment() {
        Signed e1 = f.close(1, f.cert.hash(), 0);
        assertDeclined(Reason.NOT_A_PAYMENT, bundle(f.cert, f.stamp, Arrays.asList(e1)));
    }

    @Test
    void entryForUnknownRequestIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.state = null;
        assertDeclined(Reason.REQUEST_NOT_OPEN, f.validBundle(), ctx);
    }

    // "What you see is what you sign": malware shows ₦4,000 but gets ₦9,000 signed.
    @Test
    void entryForDifferentAmountIsDeclined() {
        Signed e1 = f.pay(1, f.cert.hash(), 900_000, 900_000, new long[0], MERCHANT, POS, REQUEST_ID, NONCE);
        assertDeclined(Reason.REQUEST_MISMATCH, bundle(f.cert, f.stamp, Arrays.asList(e1)));
    }

    @Test
    void entryNamingAnotherMerchantOrNonceIsDeclined() {
        Signed otherMerchant = f.pay(1, f.cert.hash(), REQUEST_AMOUNT, REQUEST_AMOUNT, new long[0],
                OTHER_MERCHANT, POS, REQUEST_ID, NONCE);
        assertDeclined(Reason.REQUEST_MISMATCH, bundle(f.cert, f.stamp, Arrays.asList(otherMerchant)));
        Signed oldNonce = f.pay(1, f.cert.hash(), REQUEST_AMOUNT, REQUEST_AMOUNT, new long[0],
                MERCHANT, POS, REQUEST_ID, id(0x55));
        assertDeclined(Reason.REQUEST_MISMATCH, bundle(f.cert, f.stamp, Arrays.asList(oldNonce)));
    }

    // Request rule 4: one request accepts at most one entry.
    @Test
    void secondDifferentEntryForAcceptedRequestIsDeclined() {
        List<Signed> log = f.validLog(f.cert);
        Fixture.Ctx ctx = f.ctx();
        Signed someOtherEntry = f.payForRequest(1, f.cert.hash(), REQUEST_AMOUNT, new long[0]);
        ctx.state = RequestState.accepted(f.decodedRequest(), someOtherEntry,
                f.acceptance(f.pos, someOtherEntry, 1));
        assertDeclined(Reason.REQUEST_ALREADY_USED, bundle(f.cert, f.stamp, log), ctx);
    }

    // ---- request rule 3: idempotent re-send ----

    // The acceptance never reached the customer, so it sends the same entry again. The merchant
    // already has the money: it must return the same acceptance, not decline and not count it
    // twice, even if its limit is now full or the stamp has since gone stale.
    @Test
    void exactResendReturnsStoredAcceptanceWithoutCountingAgain() {
        List<Signed> log = f.validLog(f.cert);
        Signed stored = f.acceptance(f.pos, log.get(1), 2);
        Fixture.Ctx ctx = f.ctx();
        ctx.state = RequestState.accepted(f.decodedRequest(), log.get(1), stored);
        ctx.acceptedSinceSync = ctx.offlineLimit; // window full
        ctx.now = NOW + MerchantVerifier.STAMP_MAX_AGE_SECONDS; // stamp now stale
        ctx.lastSyncAt = ctx.now - 60;

        Result<MerchantVerifier.Decision> r = verify(bundle(f.cert, f.stamp, log), ctx);
        assertTrue(r.isOk(), r.toString());
        assertTrue(r.value().isResend());
        assertArrayEquals(stored.encoded(), r.value().storedAcceptance().encoded());
    }

    // ---- 12. merchant limit ----

    @Test
    void paymentBeyondMerchantOfflineLimitIsDeclined() {
        Fixture.Ctx ctx = f.ctx();
        ctx.acceptedSinceSync = ctx.offlineLimit - REQUEST_AMOUNT + 1;
        assertDeclined(Reason.MERCHANT_LIMIT, f.validBundle(), ctx);
    }

    @Test
    void credentialKeyIdIsNotABatchKey() {
        // A merchant-key-signed certificate (wrong purpose) is declined like any forgery.
        Signed wrongPurpose = f.certSignedBy(f.merchantIssuer, MERCHANT_KEY_ID, BATCH);
        assertDeclined(Reason.CERT_SIGNATURE, bundle(wrongPurpose, f.stamp, f.validLog(wrongPurpose)));
    }
}
