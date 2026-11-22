package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.ledger.Ledger.Account;
import com.offgridtap.platform.settlement.Alerts;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.simulator.DoubleSigningKeys;
import com.offgridtap.simulator.HttpPlatform;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.World;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Timed release: the customer's phone is lost or away. From another device (signed in at the
 * partner) they ask for their offline money back. The batch is blocked at once, so no new stamp
 * is issued; 60 h after its last stamp no merchant can still accept it and every merchant that
 * did has had its sync window, so the hold minus claims received is released. A claim that still
 * turns up is paid from the loss reserve and recorded as owed by the customer.
 */
class TimedReleaseIntegrationTest extends PlatformTestSupport {

    private static final long L = 1_000_000;
    private static final long HOUR = 3600;
    private static final long DAY = 24 * HOUR;
    private static final HexFormat HEX = HexFormat.of();

    @Autowired
    SettlementWorker worker;

    @Autowired
    com.offgridtap.platform.claims.Reviews reviews;

    @Autowired
    Claims claims;

    @Autowired
    Ledger ledger;

    @Autowired
    Alerts alerts;

    private final World world = new World(Instant.now().getEpochSecond());
    private MockBankClient bank;

    private TestPhones phones() throws java.io.IOException {
        bank = new MockBankClient(bankUrl);
        return new TestPhones(platformUrl(), bankUrl, world);
    }

    @AfterEach
    void invariantsHold() {
        assertEquals(List.of(), invariants.violations());
    }

    // ---- helpers ----

    /** The customer signs in at the partner on another device and asks for the release. */
    private CborValue.Map requestRelease(TestPhones.Customer c) throws Exception {
        return requestRelease(bank.token(c.bankId));
    }

    private CborValue.Map requestRelease(String partnerToken) throws Exception {
        return new HttpPlatform(platformUrl()).call("/v1/batches/release", CborMaps.builder()
                .bytes(0, partnerToken.getBytes(StandardCharsets.UTF_8)).encode());
    }

    private long lastStamp(byte[] batch) {
        return db.sql("SELECT extract(epoch FROM last_stamp_at)::bigint FROM batches WHERE batch_id = ?")
                .param(batch).query(Long.class).single();
    }

    private String status(byte[] batch) {
        return db.sql("SELECT status FROM batches WHERE batch_id = ?").param(batch).query(String.class).single();
    }

    private Claims.Claim claim(byte[] batch, int entryNo, int history) {
        return claims.find(batch, entryNo, history).orElseThrow();
    }

    private boolean timedReleased(byte[] batch) {
        return db.sql("SELECT timed_release_at IS NOT NULL FROM batches WHERE batch_id = ?").param(batch)
                .query(Boolean.class).single();
    }

    private long receivables(byte[] batch) {
        return db.sql("SELECT count(*) FROM customer_receivables WHERE batch_id = ?").param(batch)
                .query(Long.class).single();
    }

    private static Instant at(long epochSeconds) {
        return Instant.ofEpochSecond(epochSeconds);
    }

    // ---- tests ----

    // Done criterion: a late claim after a timed release. A's claim arrived in time and is paid
    // from the hold; the timed release then frees the rest; B's claim arrives after it and is
    // paid from the reserve, and the customer owes it (a receivable; collection is the partner's).
    @Test
    void lateClaimAfterTimedReleaseIsPaidFromTheReserveAndRecordedAsOwed() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        TestPhones.pay(a, c, 300_000);
        TestPhones.pay(b, c, 200_000);
        byte[] batch = c.batchId();
        a.uploadAll();
        worker.drain(Instant.now());
        assertEquals(ClaimState.PAID, claim(batch, 1, 1).state());

        CborValue.Map r = requestRelease(c);
        assertArrayEquals(batch, ((CborValue.Bytes) r.get(0)).value());
        long due = ((CborValue.Uint) r.get(1)).value();
        assertEquals(lastStamp(batch) + 60 * HOUR, due, "48 h stamp life + 12 h merchant sync window");
        assertEquals("BLOCKED", status(batch));

        worker.runTimedReleases(at(due - HOUR)); // other tests' batches may be due; this one isn't
        assertFalse(timedReleased(batch), "not before 60 h");
        worker.drain(at(due - HOUR));
        assertEquals(L - 300_000, bank.held(c.bankId));

        assertTrue(worker.runTimedReleases(at(due + 1)) >= 1);
        worker.drain(at(due + 1));
        assertEquals(0, bank.held(c.bankId), "hold minus claims received released");
        assertEquals(1_200_000, bank.balance(c.bankId));
        assertEquals(0, ledger.balance(Account.CUSTOMER_HOLD, HEX.formatHex(batch)));

        long[] up = b.uploadAll();
        assertEquals(1, up[0]);
        Claims.Claim late = claim(batch, 2, 1);
        assertEquals(Claims.PaidFrom.RESERVE, late.paidFrom());
        worker.drain(at(due + HOUR));
        assertEquals(ClaimState.PAID, claim(batch, 2, 1).state());
        assertEquals(200_000, bank.paidTo(b.account), "the merchant is paid in full");
        assertEquals(1_200_000, bank.balance(c.bankId), "nothing collected automatically");
        assertEquals(1, receivables(batch));
        assertEquals(200_000, ledger.balance(Account.CUSTOMER_RECEIVABLE, HEX.formatHex(c.platform.customerRef())));
    }

    // Blocking is immediate: no new stamp, so offline use stops within 48 h. Asking twice
    // changes nothing; nothing is released before the claims have had their time.
    @Test
    void requestBlocksAtOnceStopsStampsAndIsIdempotent() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        byte[] batch = c.batchId();
        long stamped = lastStamp(batch);

        long due = ((CborValue.Uint) requestRelease(c).get(1)).value();
        assertFalse(c.wallet.refreshStamp(c.platform).isOk(), "no stamp for a blocked batch");
        assertEquals(stamped, lastStamp(batch));
        CborValue.Map again = requestRelease(c);
        assertArrayEquals(batch, ((CborValue.Bytes) again.get(0)).value());
        assertEquals(due, ((CborValue.Uint) again.get(1)).value());
        assertEquals(L, bank.held(c.bankId), "nothing released yet");
        assertEquals(1L, db.sql("SELECT count(*) FROM batches WHERE batch_id = ? AND release_requested_at IS NOT NULL")
                .param(batch).query(Long.class).single());

        assertTrue(worker.runTimedReleases(at(due + 1)) >= 1);
        worker.drain(at(due + 1));
        assertEquals(0, bank.held(c.bankId));
        assertEquals(1_500_000, bank.balance(c.bankId), "nothing spent, nothing charged");
        assertTrue(timedReleased(batch));
        worker.runTimedReleases(at(due + DAY));
        assertEquals(1L, db.sql("SELECT count(*) FROM hold_releases WHERE batch_id = ? AND reason = 'TIMED'")
                .param(batch).query(Long.class).single(), "released once");
        HttpPlatform.PlatformError none = assertThrows(HttpPlatform.PlatformError.class, () -> requestRelease(c));
        assertEquals(404, none.status, "no open batch left to release");
    }

    // Only the partner can vouch for the customer: an unknown token blocks nothing.
    @Test
    void unknownPartnerTokenIsRefused() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> requestRelease("tok_not-a-real-token"));
        assertEquals(403, e.status);
        assertEquals("OPEN", status(c.batchId()));
    }

    // A batch blocked by a conflict is released on the same timer. The conflicting history is
    // OffGridTap's loss (broken hardware), never a customer receivable.
    @Test
    void conflictBlockedBatchIsReleasedOnTheTimerWithoutAReceivable() throws Exception {
        TestPhones.Customer c = phones().customer(new DoubleSigningKeys());
        TestPhones.Merchant a = phones().merchant();
        TestPhones.Merchant b = phones().merchant();
        byte[] before = c.store.load();
        TestPhones.pay(a, c, 300_000);
        a.uploadAll();
        c.store.save(before); // rollback; the broken keys sign entry 1 again
        c.reopen();
        TestPhones.pay(b, c, 250_000);
        byte[] batch = c.batchId();
        assertEquals(1, b.uploadAll()[3], "conflict reported");
        worker.drain(Instant.now());
        assertEquals("BLOCKED", status(batch));
        Claims.Claim other = claims.forBatch(batch).stream().filter(x -> x.history() > 1).findFirst().orElseThrow();
        assertEquals(Claims.PaidFrom.RESERVE, other.paidFrom());
        assertEquals(250_000, bank.paidTo(b.account));
        assertEquals(L - 300_000, bank.held(c.bankId), "a blocked batch keeps its hold until the timer");
        long due = lastStamp(batch) + SettlementWorker.TIMED_RELEASE_DELAY_SECONDS;

        assertTrue(worker.runTimedReleases(at(due + 1)) >= 1);
        worker.drain(at(due + 1));
        assertEquals(0, bank.held(c.bankId), "hold minus the captured first-history claim");
        assertEquals(1_200_000, bank.balance(c.bankId), "charged for the first history only");
        assertEquals(0, receivables(batch), "broken hardware is OffGridTap's loss");
    }

    // Rule A: a first-history reserve claim after a timed release whose acceptance was made under a
    // sync the merchant pulled AFTER the batch was blocked is suspicious — the merchant already had
    // the block list naming this batch and should have declined. It goes to review, not auto-pay,
    // and rejecting it charges the customer nothing.
    @Test
    void suspiciousClaimAfterTimedReleaseIsReviewedAndRejectingItChargesNothing() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.pay(a, c, 300_000);
        byte[] batch = c.batchId();

        long due = ((CborValue.Uint) requestRelease(c).get(1)).value();
        // Make the acceptance's sync look as if the merchant pulled it after the block.
        long blockAt = db.sql("SELECT extract(epoch FROM release_requested_at)::bigint FROM batches WHERE batch_id = ?")
                .param(batch).query(Long.class).single();
        db.sql("UPDATE merchant_syncs SET synced_at = ? WHERE merchant_ref = ? AND pos_id = ?")
                .params(Times.sql(at(blockAt + HOUR)), a.ref, a.posId).update();

        assertTrue(worker.runTimedReleases(at(due + 1)) >= 1);
        worker.drain(at(due + 1));

        a.uploadAll();
        Claims.Claim claim = claim(batch, 1, 1);
        assertEquals(ClaimState.REVIEW, claim.state(), "suspicious claim is held for a person");
        assertEquals(Claims.PaidFrom.RESERVE, claim.paidFrom());
        assertEquals(0, bank.paidTo(a.account), "not paid before a person decides");
        long caseId = reviews.openCase(batch, 1, 1).orElseThrow();

        reviews.resolve(caseId, com.offgridtap.platform.claims.Reviews.Decision.REJECT);
        worker.drain(at(due + HOUR));
        assertEquals(ClaimState.REJECTED, claim(batch, 1, 1).state());
        assertEquals(0, bank.paidTo(a.account), "a rejected claim is never paid");
        assertEquals(0, receivables(batch), "and the customer owes nothing for it");
    }

    // Rule A, approved: a person confirms the suspicious claim is real, so the merchant is paid from
    // the reserve and the customer owes it, exactly as an honest late claim would have been.
    @Test
    void approvingASuspiciousClaimPaysTheMerchantAndChargesTheCustomer() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.pay(a, c, 300_000);
        byte[] batch = c.batchId();

        long due = ((CborValue.Uint) requestRelease(c).get(1)).value();
        long blockAt = db.sql("SELECT extract(epoch FROM release_requested_at)::bigint FROM batches WHERE batch_id = ?")
                .param(batch).query(Long.class).single();
        db.sql("UPDATE merchant_syncs SET synced_at = ? WHERE merchant_ref = ? AND pos_id = ?")
                .params(Times.sql(at(blockAt + HOUR)), a.ref, a.posId).update();
        worker.runTimedReleases(at(due + 1));
        worker.drain(at(due + 1));
        a.uploadAll();
        long caseId = reviews.openCase(batch, 1, 1).orElseThrow();

        reviews.resolve(caseId, com.offgridtap.platform.claims.Reviews.Decision.APPROVE);
        worker.drain(at(due + HOUR));
        assertEquals(ClaimState.PAID, claim(batch, 1, 1).state());
        assertEquals(300_000, bank.paidTo(a.account), "the merchant is paid in full");
        assertEquals(1, receivables(batch), "the customer owes it");
        assertEquals(300_000, ledger.balance(Account.CUSTOMER_RECEIVABLE, HEX.formatHex(c.platform.customerRef())));
    }

    // After the claim window too, the window rule wins: review, and never charged to the
    // customer, even though the timed release has run.
    @Test
    void claimAfterTheWindowOnAReleasedBatchGoesToReviewWithoutAReceivable() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.pay(a, c, 300_000);
        byte[] batch = c.batchId();
        long due = ((CborValue.Uint) requestRelease(c).get(1)).value();
        worker.runTimedReleases(at(due + 1));
        worker.drain(at(due + 1));
        db.sql("UPDATE batches SET expires_at = ? WHERE batch_id = ?")
                .params(Times.sql(Instant.now().minusSeconds(8 * DAY)), batch).update();

        a.uploadAll();
        assertEquals(ClaimState.REVIEW, claim(batch, 1, 1).state());
        assertEquals(Claims.PaidFrom.RESERVE, claim(batch, 1, 1).paidFrom());
        assertEquals(0, receivables(batch));
    }
}
