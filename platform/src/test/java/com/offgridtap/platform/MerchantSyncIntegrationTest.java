package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.PhoneResult;
import com.offgridtap.phone.Platform;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.platform.api.CborMaps;
import com.offgridtap.platform.api.Times;
import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.protocol.cbor.CborValue;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.DeviceRequest;
import com.offgridtap.protocol.message.MerchantSync;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.protocol.verify.Reason;
import com.offgridtap.simulator.HttpPlatform;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.NfcLink;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.Stores;
import com.offgridtap.simulator.World;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Merchant sync against the real platform: the block list reaches merchants at their next sync
 * and drops out when the batch can no longer be used offline; the limit the platform sets is the
 * one the phone enforces and the one claims are checked against; a revoked merchant can't sync;
 * the payout account can't be changed from a phone.
 */
class MerchantSyncIntegrationTest extends PlatformTestSupport {

    private static final long HOUR = 3600;
    private static final HexFormat HEX = HexFormat.of();

    @Autowired
    SettlementWorker worker;

    @Autowired
    Claims claims;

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

    private void admin(String path, long value) throws Exception {
        new HttpPlatform(platformUrl()).call("/v1/admin/" + path, CborMaps.builder().uint(0, value).encode());
    }

    private static String pos(TestPhones.Merchant m) {
        return HEX.formatHex(m.ref) + "/" + HEX.formatHex(m.posId);
    }

    private static MerchantSync sync(TestPhones.Merchant m) {
        PhoneResult<MerchantSync> r = m.terminal.sync(m.platform);
        assertTrue(r.isOk(), "sync: " + r);
        return r.value();
    }

    private static boolean lists(List<byte[]> ids, byte[] id) {
        return ids.stream().anyMatch(b -> java.util.Arrays.equals(b, id));
    }

    /** A second copy of the terminal's saved state: what a modified, cloned app would hold. */
    private MerchantTerminal clone(TestPhones.Merchant m, TestPhones p) throws Exception {
        Stores.Memory copy = new Stores.Memory();
        copy.save(m.store.load());
        return MerchantTerminal.open(copy, m.pos, m.clock, p.root); // same phone clock, as a cloned app
    }

    private static void payAt(MerchantTerminal t, TestPhones.Customer c, long amount) {
        ReaderSession reader = new ReaderSession(t);
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                reader.tap1(NfcLink.clean(c.card), t.newRequest(amount).value()));
        assertTrue(c.wallet.approve().isOk());
        ReaderSession.Tap2Result r = reader.tap2(NfcLink.clean(c.card));
        assertEquals(ReaderSession.Tap2Outcome.PAID, r.outcome, r.toString());
    }

    private static ReaderSession.Tap2Result tryPay(TestPhones.Merchant m, TestPhones.Customer c, long amount) {
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                m.reader.tap1(NfcLink.clean(c.card), m.terminal.newRequest(amount).value()));
        assertTrue(c.wallet.approve().isOk());
        return m.reader.tap2(NfcLink.clean(c.card));
    }

    private long flags(TestPhones.Merchant m, String code) {
        return db.sql("SELECT count(*) FROM merchant_flags WHERE merchant_ref = ? AND pos_id = ? AND code = ?")
                .params(m.ref, m.posId, code).query(Long.class).single();
    }

    // ---- block list ----

    // A timed-release request blocks the batch on the platform; the merchant learns it at its next
    // sync and declines. 48 h after the batch's last stamp it can't be used offline anyway, so
    // the entry leaves the list.
    @Test
    void blockedBatchReachesMerchantsAtTheirNextSyncAndExpiresFromTheList() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        new HttpPlatform(platformUrl()).call("/v1/batches/release", CborMaps.builder()
                .bytes(0, bank.token(c.bankId).getBytes(java.nio.charset.StandardCharsets.UTF_8)).encode());

        assertTrue(lists(sync(m).blockedBatches(), c.batchId()));
        ReaderSession.Tap2Result r = tryPay(m, c, 100_000);
        assertEquals(ReaderSession.Tap2Outcome.DECLINED, r.outcome);
        assertEquals(Reason.BLOCKED, r.reason);

        db.sql("UPDATE batches SET last_stamp_at = ? WHERE batch_id = ?")
                .params(Times.sql(Instant.now().minusSeconds(50 * HOUR)), c.batchId()).update();
        assertFalse(lists(sync(m).blockedBatches(), c.batchId()), "unusable offline: dropped from the list");
    }

    // An admin blocks a customer: their open batch is blocked, they are named on the list, and
    // they get no new batch.
    @Test
    void blockedCustomerIsDeclinedAndGetsNoNewBatch() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        admin("customers/" + HEX.formatHex(c.platform.customerRef()) + "/block", 1);

        MerchantSync s = sync(m);
        assertTrue(lists(s.blockedCustomers(), c.platform.customerRef()));
        assertTrue(lists(s.blockedBatches(), c.batchId()));
        assertEquals(Reason.BLOCKED, tryPay(m, c, 100_000).reason);
        assertEquals("BLOCKED", db.sql("SELECT status FROM batches WHERE batch_id = ?").param(c.batchId())
                .query(String.class).single());

        com.offgridtap.phone.CustomerWallet fresh = com.offgridtap.phone.CustomerWallet.open(new Stores.Memory(),
                new SoftwareKeys(), c.clock, p.root);
        assertFalse(fresh.refill(c.platform, 1_000_000, 5).isOk(), "blocked customers get no new batch");
    }

    // ---- revocation ----

    // A revoked merchant can't sync, so an honest app stops within 12 h. A modified app keeps
    // accepting until customers stop trusting its credential (72 h at most); those claims go to a
    // person, never straight to payment.
    @Test
    void revokedMerchantCannotSyncAndItsClaimsGoToReview() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 300_000);
        admin("merchants/" + pos(m) + "/revoke", 1);

        // The sync uploads the waiting claim first, then is refused (MERCHANT_REVOKED).
        assertEquals(PhoneResult.Error.NETWORK, m.terminal.sync(m.platform).error());
        assertEquals(ClaimState.REVIEW, claims.find(c.batchId(), 1, 1).orElseThrow().state());
        assertEquals("REVOKED_POS", db.sql("SELECT reason FROM review_cases WHERE batch_id = ?")
                .param(c.batchId()).query(String.class).single());

        // Re-provisioning does not revive it; only the explicit call does.
        assertEquals(409, assertThrows(HttpPlatform.PlatformError.class, () -> m.platform.provisionMerchant(
                m.ref, m.posId, m.pos.publicKey(), "Stall", m.account)).status);
        admin("merchants/" + pos(m) + "/revoke", 0);
        sync(m);
    }

    // ---- limits ----

    // The limit set on the platform reaches the phone at its next sync, and the phone enforces it.
    @Test
    void limitSetOnThePlatformIsTheLimitThePhoneEnforces() throws Exception {
        TestPhones p = phones();
        TestPhones.Merchant m = p.merchant();
        admin("merchants/" + pos(m) + "/limit", 2_000_000);
        assertEquals(2_000_000, sync(m).offlineLimit());
        TestPhones.pay(m, p.customer(new SoftwareKeys()), 900_000);
        TestPhones.pay(m, p.customer(new SoftwareKeys()), 900_000);
        ReaderSession.Tap2Result r = tryPay(m, p.customer(new SoftwareKeys()), 300_000);
        assertEquals(Reason.MERCHANT_LIMIT, r.reason, "₦21,000 would pass the ₦20,000 limit");
        assertEquals(400, assertThrows(HttpPlatform.PlatformError.class,
                () -> admin("merchants/" + pos(m) + "/limit", 1_000_000)).status, "below ₦20,000");
    }

    // A cloned (modified) app accepts past its limit within one window. The hold-funded claim is
    // still paid (the customer's own money, approved by the customer) but the merchant is flagged.
    @Test
    void overLimitHoldClaimIsPaidAndTheMerchantFlagged() throws Exception {
        TestPhones p = phones();
        TestPhones.Merchant m = p.merchant();
        admin("merchants/" + pos(m) + "/limit", 2_000_000);
        sync(m);                                   // this window's limit: ₦20,000
        MerchantTerminal twin = clone(m, p);
        payAt(m.terminal, p.customer(new SoftwareKeys()), 900_000);
        payAt(m.terminal, p.customer(new SoftwareKeys()), 900_000);
        TestPhones.Customer c3 = p.customer(new SoftwareKeys());
        payAt(twin, c3, 900_000);                  // the clone doesn't know: ₦27,000 in one window
        m.upload(m.terminal.claims());
        m.upload(twin.claims());
        worker.drain(Instant.now());

        assertEquals(ClaimState.PAID, claims.find(c3.batchId(), 1, 1).orElseThrow().state());
        assertEquals(2_700_000, bank.paidTo(m.account));
        assertEquals(1, flags(m, "OVER_LIMIT"));
    }

    // Over the limit and paid by the reserve (a late claim after a timed release): a person
    // decides, and the merchant is flagged.
    @Test
    void overLimitReserveClaimGoesToReview() throws Exception {
        TestPhones p = phones();
        TestPhones.Merchant m = p.merchant();
        admin("merchants/" + pos(m) + "/limit", 2_000_000);
        sync(m);
        MerchantTerminal twin = clone(m, p);
        payAt(m.terminal, p.customer(new SoftwareKeys()), 900_000);
        payAt(m.terminal, p.customer(new SoftwareKeys()), 900_000);
        TestPhones.Customer c2 = p.customer(new SoftwareKeys());
        payAt(twin, c2, 900_000);
        m.upload(m.terminal.claims());
        long due = ((CborValue.Uint) new HttpPlatform(platformUrl()).call("/v1/batches/release", CborMaps.builder()
                .bytes(0, bank.token(c2.bankId).getBytes(java.nio.charset.StandardCharsets.UTF_8)).encode())
                .get(1)).value();
        worker.runTimedReleases(Instant.ofEpochSecond(due + 1));
        worker.drain(Instant.ofEpochSecond(due + 1));

        m.upload(twin.claims());
        Claims.Claim late = claims.find(c2.batchId(), 1, 1).orElseThrow();
        assertEquals(Claims.PaidFrom.RESERVE, late.paidFrom());
        assertEquals(ClaimState.REVIEW, late.state());
        assertEquals("OVER_LIMIT", db.sql("SELECT reason FROM review_cases WHERE batch_id = ?")
                .param(c2.batchId()).query(String.class).single());
        assertEquals(1, flags(m, "OVER_LIMIT"));
    }

    // Claims are checked against the limit their sync carried. Lowering the limit afterwards
    // doesn't make an honest earlier window look over the limit.
    @Test
    void loweredLimitDoesNotFlagAnEarlierWindow() throws Exception {
        TestPhones p = phones();
        TestPhones.Merchant m = p.merchant();     // window limit ₦50,000
        for (int i = 0; i < 3; i++) {
            TestPhones.pay(m, p.customer(new SoftwareKeys()), 900_000);
        }
        admin("merchants/" + pos(m) + "/limit", 2_000_000); // ₦27,000 is over the new ₦20,000
        m.upload(m.terminal.claims());
        worker.drain(Instant.now());
        assertEquals(2_700_000, bank.paidTo(m.account));
        assertEquals(0, flags(m, "OVER_LIMIT"));
    }

    // An acceptance naming a sync the platform never issued proves nothing about its window.
    @Test
    void acceptanceNamingAnUnknownSyncIsRefused() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 300_000);
        Platform.Claim genuine = m.terminal.claims().get(0);
        AcceptanceRecord a = AcceptanceRecord.decode(Signed.decode(genuine.acceptance));
        byte[] body = AcceptanceRecord.body(a.entryHash(), a.batchId(), a.entryNo(), a.merchantRef(), a.posId(),
                a.acceptedAt(), 999);
        byte[] forged = Signed.of(body, m.pos.sign(body)).encoded();
        long[] up = m.upload(List.of(new Platform.Claim(genuine.bundle, forged)));
        assertEquals(1, up[2], "refused");
        assertTrue(claims.find(c.batchId(), 1, 1).isEmpty());
    }

    // A clone keeps labelling acceptances with an old window after the real terminal synced
    // again; the customer's stamp, issued after that newer sync, gives it away.
    @Test
    void acceptanceLabelledWithAnOlderWindowThanItsStampIsFlagged() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        MerchantTerminal twin = clone(m, p);      // window k
        sync(m);                                      // window k+1 recorded on the platform
        Thread.sleep(1100);                           // stamps and syncs are whole seconds
        assertTrue(c.wallet.refreshStamp(c.platform).isOk());
        payAt(twin, c, 200_000);                  // labelled k, stamp newer than k+1
        m.upload(twin.claims());
        assertEquals(1, flags(m, "MISLABELLED_WINDOW"));
    }

    // ---- reserve cover ----

    // In Model C the reserve is exposed only up to the merchants' offline limits, so limits may
    // not add up to more than the reserve covers.
    @Test
    void limitsCannotExceedWhatTheReserveCovers() throws Exception {
        TestPhones p = phones();
        TestPhones.Merchant m = p.merchant();
        long total = db.sql("SELECT COALESCE(SUM(offline_limit), 0) FROM merchants WHERE revoked = false")
                .query(Long.class).single();
        long previous = bank.setReserve(total + 1_000_000);
        try {
            assertEquals(409, assertThrows(HttpPlatform.PlatformError.class,
                    () -> admin("merchants/" + pos(m) + "/limit", 10_000_000)).status);
            assertEquals(409, assertThrows(HttpPlatform.PlatformError.class, p::merchant).status,
                    "a new POS's default limit doesn't fit either");
            admin("merchants/" + pos(m) + "/limit", 6_000_000); // +₦10,000 fits
        } finally {
            bank.setReserve(previous);
        }
    }

    // ---- payout account and credential ----

    // The payout account is set by the admin call only: a sync carries no account, and
    // re-provisioning keeps the registered one.
    @Test
    void payoutAccountCannotBeChangedFromAPhone() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TreeMap<Long, CborValue> payload = new TreeMap<>();
        payload.put(0L, new CborValue.Bytes(m.ref));
        payload.put(1L, new CborValue.Bytes("attacker-account".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        byte[] body = DeviceRequest.body(m.posId, m.platform.challenge(), DeviceRequest.MERCHANT_SYNC,
                new CborValue.Map(payload));
        assertEquals(400, assertThrows(HttpPlatform.PlatformError.class,
                () -> m.platform.merchantSync(Signed.of(body, m.pos.sign(body)).encoded())).status);

        m.platform.provisionMerchant(m.ref, m.posId, m.pos.publicKey(), "Stall", "attacker-account");
        TestPhones.pay(m, c, 300_000);
        m.upload(m.terminal.claims());
        worker.drain(Instant.now());
        assertEquals(300_000, bank.paidTo(m.account));
        assertEquals(0, bank.paidTo("attacker-account"));
    }

    // Credentials last 72 h and are renewed at every sync.
    @Test
    void credentialIsRenewedAtSync() throws Exception {
        TestPhones p = phones();
        TestPhones.Merchant m = p.merchant();
        long before = m.terminal.credential().issuedAt();
        Thread.sleep(1100);
        sync(m);
        assertTrue(m.terminal.credential().issuedAt() > before);
        assertEquals(m.terminal.credential().issuedAt() + 72 * HOUR, m.terminal.credential().expiresAt());
    }
}
