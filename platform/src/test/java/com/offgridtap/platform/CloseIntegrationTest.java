package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.ledger.Ledger;
import com.offgridtap.platform.ledger.Ledger.Account;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.simulator.DoubleSigningKeys;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.NfcLink;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.World;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * CLOSE releases L − T, the room never used, at once. The rest stays: accepted entries until
 * captured, pending or voided entries until claimed or the claim window ends. So after a CLOSE
 * the remaining hold is always T minus what has been captured.
 */
class CloseIntegrationTest extends PlatformTestSupport {

    private static final long L = 1_000_000;
    private static final long HOUR = 3600;

    @Autowired
    SettlementWorker worker;

    @Autowired
    Claims claims;

    @Autowired
    Ledger ledger;

    private final World world = new World(Instant.now().getEpochSecond());
    private MockBankClient bank;

    private TestPhones phones() throws java.io.IOException {
        bank = new MockBankClient(bankUrl);
        return new TestPhones(platformUrl(), bankUrl, world);
    }

    @AfterEach
    void bankBackToNormalAndInvariantsHold() throws Exception {
        MockBankClient b = new MockBankClient(bankUrl);
        b.loseResponse("release", false);
        b.outage("capture", false);
        assertEquals(List.of(), invariants.violations());
    }

    private long ledgerHold(TestPhones.Customer c) {
        return ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(c.batchId()));
    }

    private static void closeAndUpload(TestPhones.Customer c) {
        assertTrue(c.wallet.close().isOk(), "CLOSE signed");
        assertTrue(c.wallet.upload(c.platform).isOk(), "CLOSE uploaded");
    }

    // CLOSE releases L − T at once while T stays held for the payment. (Captures are switched
    // off at the bank to see that moment.) The customer's upload carries its acceptance, so the
    // claim is paid; the merchant's own upload after the CLOSE is a duplicate and moves nothing.
    @Test
    void closeReleasesUnusedRoomAndTStaysHeldUntilCaptured() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 400_000);
        byte[] batch = c.batchId();
        String holdRef = c.holdRef();

        bank.outage("capture", true);
        closeAndUpload(c);
        worker.drain(Instant.now());
        assertEquals("CLOSED", db.sql("SELECT status FROM batches WHERE batch_id = ?").param(batch)
                .query(String.class).single());
        assertEquals(400_000L, db.sql("SELECT closed_total FROM batches WHERE batch_id = ?").param(batch)
                .query(Long.class).single());
        assertEquals(400_000, bank.held(c.bankId), "L − T released at the bank; T still held");
        assertEquals(400_000, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(batch)));

        bank.outage("capture", false);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(ClaimState.PAID, claims.forBatch(batch).get(0).state());
        long[] late = m.uploadAll(); // the merchant reconnects after the CLOSE
        assertEquals(1, late[1], "a duplicate of the customer-delivered claim");
        worker.drain(Instant.now().plusSeconds(2 * HOUR));
        assertEquals(0, bank.held(c.bankId));
        assertEquals(400_000, bank.captured(holdRef), "captured once");
        assertEquals(1_100_000, bank.balance(c.bankId));
        assertEquals(0, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(batch)));
    }

    // One payment captured, one signed but never accepted (PENDING). CLOSE releases L − T only:
    // the pending amount stays held until claimed or the window ends.
    @Test
    void remainingHoldIsTMinusCaptured() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        TestPhones.pay(a, c, 300_000);
        a.uploadAll();
        worker.drain(Instant.now());
        assertEquals(L - 300_000, ledgerHold(c), "captured 300,000");

        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                b.reader.tap1(NfcLink.clean(c.card), b.terminal.newRequest(200_000).value()));
        assertTrue(c.wallet.approve().isOk()); // signed, never accepted: PENDING
        byte[] batch = c.batchId();
        closeAndUpload(c);
        worker.drain(Instant.now());

        long t = 500_000;
        long captured = 300_000;
        assertEquals(t - captured, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(batch)),
                "remaining hold = T − captured");
        assertEquals(t - captured, bank.held(c.bankId), "and the bank agrees");
    }

    // A second upload of the same CLOSE (retry, both phones, a replay) releases nothing more.
    @Test
    void closeUploadedTwiceReleasesOnce() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 400_000);
        assertTrue(c.wallet.close().isOk());
        byte[] bundle = c.wallet.logBundle();
        List<byte[]> acceptances = acceptances(c.wallet);
        c.platform.uploadLogCounting(bundle, acceptances);
        c.platform.uploadLogCounting(bundle, acceptances);
        worker.drain(Instant.now());
        assertEquals(1L, db.sql("SELECT count(*) FROM hold_releases WHERE batch_id = ?").param(c.batchId())
                .query(Long.class).single());
        assertEquals(0, bank.held(c.bankId), "600,000 released once, 400,000 captured once");
        assertEquals(1_100_000, bank.balance(c.bankId));
    }

    // The bank released but its answer was lost: the retry asks first and releases nothing more.
    @Test
    void lostReleaseAnswerReleasesOnce() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 400_000);
        byte[] batch = c.batchId();
        bank.outage("capture", true); // keep the capture out of the way
        bank.loseResponse("release", true);
        closeAndUpload(c);
        worker.drain(Instant.now());
        assertEquals(L, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(batch)),
                "not posted: the platform never heard the bank confirm");
        assertEquals(400_000, bank.held(c.bankId), "but the bank did release");

        bank.loseResponse("release", false);
        worker.drain(Instant.now().plusSeconds(HOUR));
        assertEquals(400_000, ledger.balance(Account.CUSTOMER_HOLD, HexFormat.of().formatHex(batch)));
        assertEquals(400_000, bank.held(c.bankId), "released exactly once");
    }

    // Closing ends the batch, so the customer can turn offline money on again.
    @Test
    void customerCanReArmAfterClose() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 400_000);
        closeAndUpload(c);
        worker.drain(Instant.now());
        assertEquals(CustomerWallet.Status.NONE, c.wallet.status());
        assertTrue(c.wallet.refill(c.platform, 500_000, 5).isOk(), "new batch after close");
    }

    // A blocked batch (conflict) has no trustworthy final total: no instant release.
    @Test
    void closeOnABlockedBatchReleasesNothing() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new DoubleSigningKeys());
        TestPhones.Merchant a = p.merchant();
        TestPhones.Merchant b = p.merchant();
        byte[] before = c.store.load();
        TestPhones.pay(a, c, 300_000);
        a.uploadAll();
        c.store.save(before);
        c.reopen();
        TestPhones.pay(b, c, 300_000);
        b.uploadAll(); // conflict: batch blocked
        byte[] batch = c.batchId();
        closeAndUpload(c);
        worker.drain(Instant.now());
        assertEquals("BLOCKED", db.sql("SELECT status FROM batches WHERE batch_id = ?").param(batch)
                .query(String.class).single());
        assertEquals(0L, db.sql("SELECT count(*) FROM hold_releases WHERE batch_id = ?").param(batch)
                .query(Long.class).single());
    }

    private static List<byte[]> acceptances(CustomerWallet w) {
        List<byte[]> out = new ArrayList<>();
        for (CustomerWallet.EntryRecord e : w.entries()) {
            if (e.acceptanceBytes() != null) {
                out.add(e.acceptanceBytes());
            }
        }
        return out;
    }
}
