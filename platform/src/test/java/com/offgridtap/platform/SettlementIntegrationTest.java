package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.ledger.Ledger.Account;
import com.offgridtap.platform.settlement.Alerts;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.simulator.DoubleSigningKeys;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.World;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Capture and payout against the mock bank, including its failure modes: outages, an answer
 * lost after the bank did the work, a payout to an invalid account, and retries running out.
 * The ledger must only ever show what the bank confirmed.
 */
class SettlementIntegrationTest extends PlatformTestSupport {

    private static final long PRICE = 400_000;
    private static final long HOUR = 3600;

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
        MockBankClient b = new MockBankClient(bankUrl);
        b.outage("capture", false);
        b.outage("payout", false);
        b.loseResponse("capture", false);
        b.loseResponse("payout", false);
        assertEquals(List.of(), invariants.violations());
    }

    private Claims.Claim onlyClaim(TestPhones.Customer c) {
        List<Claims.Claim> list = claims.forBatch(c.batchId());
        assertEquals(1, list.size());
        return list.get(0);
    }

    private static String key(Claims.Claim c) {
        return HexFormat.of().formatHex(c.batchId()) + ":" + c.entryNo() + ":" + c.history();
    }

    @Test
    void claimIsCapturedFromTheHoldAndPaidOut() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, PRICE);
        m.uploadAll();
        worker.drain(Instant.now());

        assertEquals(ClaimState.PAID, onlyClaim(c).state());
        assertEquals(PRICE, bank.paidTo(m.account), "merchant's registered account received the money");
        assertEquals(PRICE, bank.captured(c.holdRef()), "captured once from the hold");
        assertEquals(1_000_000 - PRICE, bank.held(c.bankId), "rest of the hold still in place");
        assertEquals(1_000_000 - PRICE, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(c.batchId())));
        assertEquals(0, ledger.balance(Account.MERCHANT_PAYABLE, HexFormat.of().formatHex(m.ref)), "nothing left owed");
    }

    // An outage delays the merchant's money; it never loses it or posts anything unconfirmed.
    @Test
    void bankDownDuringCaptureDelaysButDoesNotLose() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, PRICE);
        bank.outage("capture", true);
        m.uploadAll();
        worker.drain(Instant.now());

        Claims.Claim pending = onlyClaim(c);
        assertEquals(ClaimState.CAPTURE_PENDING, pending.state());
        assertTrue(!ledger.posted("capture:" + key(pending)), "nothing posted while the bank hasn't confirmed");
        assertEquals(1_000_000, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(c.batchId())));

        bank.outage("capture", false);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(ClaimState.PAID, onlyClaim(c).state());
        assertEquals(PRICE, bank.captured(c.holdRef()));
    }

    // The bank captured but the answer was lost. The retry asks first, so it never captures twice.
    @Test
    void lostCaptureAnswerIsNotCapturedTwice() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, PRICE);
        bank.loseResponse("capture", true);
        m.uploadAll();
        worker.drain(Instant.now());
        assertEquals(ClaimState.CAPTURE_PENDING, onlyClaim(c).state(), "platform doesn't know it worked");
        assertEquals(PRICE, bank.captured(c.holdRef()), "but the bank did capture");

        bank.loseResponse("capture", false);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(ClaimState.PAID, onlyClaim(c).state());
        assertEquals(PRICE, bank.captured(c.holdRef()), "still captured exactly once");
    }

    @Test
    void payoutOutageThenRecoveryPaysOnce() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, PRICE);
        bank.outage("payout", true);
        m.uploadAll();
        worker.drain(Instant.now());
        assertEquals(ClaimState.PAYOUT_PENDING, onlyClaim(c).state(), "captured, payout waiting");
        assertEquals(PRICE, ledger.balance(Account.MERCHANT_PAYABLE, HexFormat.of().formatHex(m.ref)));

        bank.outage("payout", false);
        bank.loseResponse("payout", true);
        worker.drain(Instant.now().plusSeconds(HOUR));
        bank.loseResponse("payout", false);
        worker.drain(Instant.now().plusSeconds(4 * HOUR));
        assertEquals(ClaimState.PAID, onlyClaim(c).state());
        assertEquals(PRICE, bank.paidTo(m.account), "paid exactly once despite the lost answer");
    }

    // Captured but the payout bounced: the merchant is still owed and the claim never reads as paid.
    @Test
    void failedPayoutIsVisibleAndNotPaid() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant("invalid-account-" + System.nanoTime());
        TestPhones.pay(m, c, PRICE);
        m.uploadAll();
        worker.drain(Instant.now());

        Claims.Claim claim = onlyClaim(c);
        assertEquals(ClaimState.PAYOUT_FAILED, claim.state());
        assertEquals(PRICE, ledger.balance(Account.MERCHANT_PAYABLE, HexFormat.of().formatHex(m.ref)), "still owed");
        assertEquals(0, bank.paidTo(m.account));
        assertTrue(alerts.raised("PAYOUT_FAILED", key(claim)));
    }

    @Test
    void captureGoesToDeadLetterWhenRetriesRunOut() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, PRICE);
        bank.outage("capture", true);
        m.uploadAll();
        for (int i = 0; i < 3; i++) {
            worker.drain(Instant.now().plusSeconds(i * 24 * HOUR));
        }
        Claims.Claim claim = onlyClaim(c);
        assertEquals(ClaimState.CAPTURE_DEAD, claim.state());
        assertTrue(alerts.raised("CAPTURE_DEAD", key(claim)));
        assertEquals(0, bank.captured(c.holdRef()));
    }

    // A capture still pending near the hold's expiry is how an outage becomes a loss: alert.
    @Test
    void pendingCaptureNearHoldExpiryRaisesAnAlert() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, PRICE);
        bank.outage("capture", true);
        m.uploadAll();
        worker.drain(Instant.now());
        Claims.Claim claim = onlyClaim(c);

        worker.alertHoldExpiryRisk(Instant.now());
        assertTrue(!alerts.raised("HOLD_EXPIRY_RISK", key(claim)), "hold still has ~16 days");
        worker.alertHoldExpiryRisk(Instant.now().plusSeconds(15 * 24 * HOUR));
        assertTrue(alerts.raised("HOLD_EXPIRY_RISK", key(claim)), "within 2 days of expiry");
    }

    // The conflicting history is paid from the loss reserve, never from the customer's hold.
    @Test
    void conflictingHistoryIsPaidFromTheReserve() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new DoubleSigningKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        byte[] before = c.store.load();
        TestPhones.pay(a, c, 900_000);
        a.uploadAll();
        c.store.save(before);
        c.reopen();
        TestPhones.pay(b, c, 900_000);
        b.uploadAll();
        long reserveBefore = ledger.balance(Account.LOSS_RESERVE, Ledger.RESERVE);
        worker.drain(Instant.now());

        assertEquals(900_000, bank.paidTo(a.account));
        assertEquals(900_000, bank.paidTo(b.account), "both good-faith merchants paid");
        assertEquals(900_000, bank.captured(c.holdRef()), "the hold paid only one history");
        assertEquals(reserveBefore - 900_000, ledger.balance(Account.LOSS_RESERVE, Ledger.RESERVE), "reserve paid the other");
    }
}
