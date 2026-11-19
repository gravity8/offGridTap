package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.ledger.Ledger.Account;
import com.offgridtap.platform.settlement.Alerts;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.simulator.HttpPlatform;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.NfcLink;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.World;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Claim window, voided entries and manual review. Unclaimed money is released when the window
 * ends and never charged; a merchant holding a real acceptance for an entry the customer voided,
 * or claiming after the window, is not turned away but sent to a person.
 */
class WindowAndReviewIntegrationTest extends PlatformTestSupport {

    private static final long L = 1_000_000;
    private static final long HOUR = 3600;
    private static final long DAY = 24 * HOUR;
    private static final HexFormat HEX = HexFormat.of();

    @Autowired
    SettlementWorker worker;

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
    void bankBackToNormalAndInvariantsHold() throws Exception {
        new MockBankClient(bankUrl).outage("capture", false);
        assertEquals(List.of(), invariants.violations());
    }

    // ---- helpers ----

    /**
     * Merchant {@code m} accepts and signs an acceptance, but the field drops before it reaches
     * the customer: the merchant holds a real claim, the customer's entry stays PENDING.
     */
    private static void acceptButCustomerNeverHears(TestPhones.Merchant m, TestPhones.Customer c, long amount) {
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                m.reader.tap1(NfcLink.clean(c.card), m.terminal.newRequest(amount).value()));
        assertTrue(c.wallet.approve().isOk());
        for (int k = 0; k < 64; k++) {
            ReaderSession.Tap2Result r = m.reader.tap2(NfcLink.dropBefore(c.card, k));
            if (r.outcome == ReaderSession.Tap2Outcome.PAID_UNCONFIRMED) {
                int last = c.wallet.entries().size() - 1;
                assertEquals(CustomerWallet.EntryStatus.PENDING, c.wallet.entries().get(last).status());
                return;
            }
            assertEquals(ReaderSession.Tap2Outcome.LINK_LOST, r.outcome, "drop before " + k);
        }
        throw new AssertionError("tap 2 never reached the acceptance");
    }

    /** Signed, then the customer walks away before tap 2: nobody holds an acceptance. */
    private static void signAndWalkAway(TestPhones.Merchant m, TestPhones.Customer c, long amount) {
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                m.reader.tap1(NfcLink.clean(c.card), m.terminal.newRequest(amount).value()));
        assertTrue(c.wallet.approve().isOk());
    }

    private Claims.Claim only(byte[] batch, int entryNo) {
        return claims.find(batch, entryNo, 1).orElseThrow();
    }

    private long openCase(byte[] batch, int entryNo, String reason) {
        return db.sql("SELECT case_id FROM review_cases WHERE batch_id = ? AND entry_no = ? AND history = 1"
                        + " AND state = 'OPEN' AND reason = ?")
                .params(batch, entryNo, reason).query(Long.class).single();
    }

    private void resolve(long caseId, long decision) throws Exception {
        new HttpPlatform(platformUrl()).call("/v1/admin/reviews/" + caseId,
                CborMaps.builder().uint(0, decision).encode());
    }

    /** Moves the batch's end 8 days into the past: its claim window (7 days) has ended. */
    private void endWindow(byte[] batch) {
        db.sql("UPDATE batches SET expires_at = ? WHERE batch_id = ?")
                .params(Times.sql(Instant.now().minusSeconds(8 * DAY)), batch).update();
    }

    private String status(byte[] batch) {
        return db.sql("SELECT status FROM batches WHERE batch_id = ?").param(batch).query(String.class).single();
    }

    // ---- voided entries ----

    // Merchant A holds a real acceptance the customer never received; the customer then pays B,
    // whose entry voids A's. A's claim is not refused (A did nothing wrong) and not paid
    // automatically (the customer believes it never happened): it goes to a person, and only
    // an approval moves the money.
    @Test
    void claimOnAVoidedEntryGoesToReviewAndApprovalPaysFromTheHold() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        acceptButCustomerNeverHears(a, c, 300_000);
        TestPhones.pay(b, c, 200_000); // entry 2 voids entry 1
        byte[] batch = c.batchId();

        b.uploadAll();
        long[] up = a.uploadAll();
        assertEquals(1, up[0], "recorded, not refused");
        assertEquals(ClaimState.REVIEW, only(batch, 1).state());
        assertEquals(Claims.PaidFrom.HOLD, only(batch, 1).paidFrom());
        worker.drain(Instant.now());
        assertEquals(0, bank.paidTo(a.account), "nothing paid before a person decides");
        assertEquals(200_000, bank.paidTo(b.account));

        resolve(openCase(batch, 1, "VOIDED"), 1);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(ClaimState.PAID, only(batch, 1).state());
        assertEquals(300_000, bank.paidTo(a.account));
        assertEquals(L - 500_000, ledger.balance(Account.CUSTOMER_HOLD, HEX.formatHex(batch)));
    }

    // A rejected claim ends there: never captured, never paid. A decision is final.
    @Test
    void rejectedReviewNeverPaysAndCannotBeReopened() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        acceptButCustomerNeverHears(a, c, 300_000);
        TestPhones.pay(b, c, 200_000);
        byte[] batch = c.batchId();
        b.uploadAll();
        a.uploadAll();

        long caseId = openCase(batch, 1, "VOIDED");
        resolve(caseId, 2);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(ClaimState.REJECTED, only(batch, 1).state());
        assertEquals(0, bank.paidTo(a.account));
        HttpPlatform.PlatformError again = assertThrows(HttpPlatform.PlatformError.class, () -> resolve(caseId, 1));
        assertEquals(409, again.status);
        assertEquals(ClaimState.REJECTED, only(batch, 1).state());
    }

    // A customer whose own upload voids an entry and also carries the acceptance for it is
    // contradicting itself (a modified SDK trying to push an honest merchant into review). The
    // acceptance proves the payment: pay it, and flag the customer.
    @Test
    void customerVoidingAnEntryItHoldsTheAcceptanceForIsPaidAndFlagged() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        acceptButCustomerNeverHears(a, c, 300_000);
        TestPhones.pay(b, c, 200_000);
        byte[] batch = c.batchId();

        byte[] acceptanceForEntry1 = a.terminal.claims().get(0).acceptance;
        c.platform.uploadLogCounting(c.wallet.logBundle(), List.of(acceptanceForEntry1));
        worker.drain(Instant.now());
        assertEquals(ClaimState.PAID, only(batch, 1).state());
        assertEquals(300_000, bank.paidTo(a.account));
        String ref = HEX.formatHex(batch) + ":1:1";
        assertEquals(1L, db.sql("SELECT count(*) FROM customer_flags WHERE code = 'VOIDED_BUT_ACCEPTED' AND ref = ?")
                .param(ref).query(Long.class).single());
        assertTrue(alerts.raised("VOIDED_BUT_ACCEPTED", ref));
    }

    // The void can arrive after the claim was already paid. The merchant keeps the money (the
    // acceptance is the proof); a person is told.
    @Test
    void voidSeenAfterTheClaimRaisesAnAlert() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        acceptButCustomerNeverHears(a, c, 300_000);
        TestPhones.pay(b, c, 200_000);
        byte[] batch = c.batchId();

        a.uploadAll();
        worker.drain(Instant.now());
        assertEquals(ClaimState.PAID, only(batch, 1).state());
        b.uploadAll();
        assertTrue(alerts.raised("VOIDED_AFTER_CLAIM", HEX.formatHex(batch) + ":1:1"));
        assertEquals(ClaimState.PAID, only(batch, 1).state());
    }

    // Many voids from one customer is the pattern of a modified SDK; it raises VOID_RATE.
    @Test
    void manyVoidsFromOneCustomerRaiseAnAlert() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        for (int i = 0; i < 3; i++) {
            signAndWalkAway(p.merchant(), c, 100_000);
        }
        TestPhones.pay(p.merchant(), c, 100_000); // entries 2, 3, 4 void 1, 2, 3
        assertTrue(c.wallet.upload(c.platform).isOk());
        assertEquals(3L, db.sql("SELECT count(*) FROM voided_entries WHERE batch_id = ?").param(c.batchId())
                .query(Long.class).single());
        assertTrue(alerts.raised("VOID_RATE", HEX.formatHex(c.platform.customerRef())));
    }

    // ---- claim window ----

    // Nobody claimed within 7 days of the batch's end: the whole hold is released and the
    // customer is never charged. The merchant who turns up afterwards goes to review; if
    // approved, the loss reserve pays, not the customer.
    @Test
    void windowReleasesUnclaimedMoneyAndALateClaimIsReviewedAndPaidFromTheReserve() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.pay(a, c, 300_000);
        byte[] batch = c.batchId();

        endWindow(batch);
        assertTrue(worker.closeWindows(Instant.now()) >= 1);
        worker.drain(Instant.now());
        assertEquals(0, bank.held(c.bankId), "everything released");
        assertEquals(0, ledger.balance(Account.CUSTOMER_HOLD, HEX.formatHex(batch)));
        assertEquals("CLOSED", status(batch));
        worker.closeWindows(Instant.now()); // counts other tests' batches too; check this one
        assertEquals(1L, db.sql("SELECT count(*) FROM hold_releases WHERE batch_id = ? AND reason = 'WINDOW'")
                .param(batch).query(Long.class).single(), "a window closes once");

        long[] up = a.uploadAll();
        assertEquals(1, up[0]);
        assertEquals(ClaimState.REVIEW, only(batch, 1).state());
        assertEquals(Claims.PaidFrom.RESERVE, only(batch, 1).paidFrom());
        resolve(openCase(batch, 1, "LATE"), 1);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(ClaimState.PAID, only(batch, 1).state());
        assertEquals(300_000, bank.paidTo(a.account));
        assertEquals(1_500_000, bank.balance(c.bankId), "customer never charged");
    }

    // At the window's end, money owed to claims still in flight stays held; only the rest is
    // released. Here: one claim stuck at capture (300,000) and one entry never claimed (200,000).
    @Test
    void windowKeepsMoneyForClaimsInFlight() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        TestPhones.pay(a, c, 300_000);
        TestPhones.pay(b, c, 200_000);
        byte[] batch = c.batchId();
        String holdRef = c.holdRef();

        bank.outage("capture", true);
        a.uploadAll();
        worker.drain(Instant.now());
        assertEquals(ClaimState.CAPTURE_PENDING, only(batch, 1).state());

        endWindow(batch);
        worker.closeWindows(Instant.now());
        worker.drain(Instant.now());
        assertEquals(300_000, bank.held(c.bankId), "only the in-flight claim stays held");
        assertTrue(alerts.raised("HELD_AFTER_WINDOW", HEX.formatHex(batch)));

        bank.outage("capture", false);
        worker.drain(Instant.now().plusSeconds(DAY));
        assertEquals(ClaimState.PAID, only(batch, 1).state());
        assertEquals(0, bank.held(c.bankId));
        assertEquals(300_000, bank.captured(holdRef));
        assertEquals(1_200_000, bank.balance(c.bankId), "charged for the claimed payment only");
        assertEquals(0, ledger.balance(Account.CUSTOMER_HOLD, HEX.formatHex(batch)));
    }
}
