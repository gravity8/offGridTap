package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CardService;
import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.Platform;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.platform.claims.ClaimState;
import com.offgridtap.platform.claims.Claims;
import com.offgridtap.protocol.message.AcceptanceRecord;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.Signed;
import com.offgridtap.simulator.DoubleSigningKeys;
import com.offgridtap.simulator.HttpPlatform;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.NfcLink;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.SoftwareSigner;
import com.offgridtap.simulator.Stores;
import com.offgridtap.simulator.World;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The claims engine end to end: real offline payments between simulated phones, then uploads
 * from either phone to the running platform. Checks dedupe, races, conflicts at earlier
 * positions, and that nothing unproven becomes a claim.
 */
class ClaimsIntegrationTest extends PlatformTestSupport {

    @Autowired
    Claims claims;

    private final World world = new World(Instant.now().getEpochSecond());

    @AfterEach
    void moneyInvariantsHold() {
        assertEquals(List.of(), invariants.violations());
    }

    private TestPhones phones() throws java.io.IOException {
        return new TestPhones(platformUrl(), bankUrl, world);
    }

    @Test
    void merchantUploadCreatesAValidatedClaimOnTheHold() throws Exception {
        TestPhones.Customer c = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        TestPhones.pay(m, c, 400_000);
        long[] counts = m.upload(m.terminal.claims());
        assertEquals(1, counts[0], "accepted");
        List<Claims.Claim> list = claims.forBatch(c.batchId());
        assertEquals(1, list.size());
        assertEquals(400_000, list.get(0).amount());
        assertEquals(ClaimState.CAPTURE_PENDING, list.get(0).state(), "validated and queued for capture");
        assertEquals(Claims.PaidFrom.HOLD, list.get(0).paidFrom());
        assertArrayEquals(m.ref, list.get(0).merchantRef());
    }

    // Either phone can deliver the claim; it is paid once.
    @Test
    void bothPhonesUploadingTheSameClaimMakeOneClaim() throws Exception {
        TestPhones.Customer c = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        TestPhones.pay(m, c, 400_000);
        assertTrue(c.wallet.upload(c.platform).isOk());
        assertEquals(1, c.platform.lastUpload()[0], "customer's upload creates it");
        long[] merchant = m.upload(m.terminal.claims());
        assertEquals(0, merchant[0]);
        assertEquals(1, merchant[1], "merchant's copy is a duplicate");
        assertEquals(1, claims.forBatch(c.batchId()).size());
    }

    // The race: both phones' uploads arrive at the same moment.
    @Test
    void simultaneousUploadsOfTheSameClaimMakeExactlyOne() throws Exception {
        TestPhones.Customer c = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        TestPhones.pay(m, c, 400_000);
        List<Platform.Claim> merchantClaims = m.terminal.claims();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<long[]>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            boolean customerSide = i % 2 == 0;
            results.add(pool.submit(() -> {
                go.await();
                if (customerSide) {
                    return c.platform.uploadLogCounting(c.wallet.logBundle(), acceptances(c));
                }
                HttpPlatform hp = new HttpPlatform(platformUrl());
                hp.uploadClaims(merchantClaims);
                return hp.lastUpload();
            }));
        }
        go.countDown();
        long accepted = 0;
        for (Future<long[]> f : results) {
            accepted += f.get()[0];
        }
        pool.shutdown();
        assertEquals(1, accepted, "exactly one upload created the claim");
        assertEquals(1, claims.forBatch(c.batchId()).size());
    }

    // Broken hardware: merchant B's log differs from merchant A's at entry 1, but B only claims
    // entry 2. The conflict must still be found, B paid from the reserve, the batch blocked.
    @Test
    void conflictAtAnEarlierUnclaimedPositionIsDetected() throws Exception {
        TestPhones.Customer c = phones().customer(new DoubleSigningKeys());
        TestPhones.Merchant a = phones().merchant();
        TestPhones.Merchant b = phones().merchant();
        byte[] before = c.store.load(); // the attacker backs up the app

        TestPhones.pay(a, c, 300_000);
        assertEquals(1, a.upload(a.terminal.claims())[0], "A's claim, first history");

        c.store.save(before); // ... and restores it; the broken keys sign entry 1 again
        c.reopen();
        TestPhones.pay(b, c, 300_000);
        TestPhones.pay(b, c, 200_000);
        List<Platform.Claim> bClaims = b.terminal.claims();
        long[] counts = b.upload(List.of(bClaims.get(1))); // only entry 2's claim; its log has B's entry 1
        assertEquals(1, counts[0]);
        assertEquals(1, counts[3], "conflict reported");

        assertEquals(1L, db.sql("SELECT count(*) FROM conflicts WHERE batch_id = ? AND entry_no = 1")
                .param(c.batchId()).query(Long.class).single(), "conflict found at entry 1");
        List<Claims.Claim> list = claims.forBatch(c.batchId());
        Claims.Claim aClaim = list.stream().filter(x -> x.entryNo() == 1).findFirst().orElseThrow();
        Claims.Claim bClaim = list.stream().filter(x -> x.entryNo() == 2).findFirst().orElseThrow();
        assertEquals(Claims.PaidFrom.HOLD, aClaim.paidFrom(), "first history from the hold");
        assertEquals(Claims.PaidFrom.RESERVE, bClaim.paidFrom(), "conflicting history from the reserve");
        assertTrue(bClaim.history() > 1);
        assertEquals("BLOCKED", db.sql("SELECT status FROM batches WHERE batch_id = ?").param(c.batchId())
                .query(String.class).single());
        assertEquals(1L, db.sql("SELECT count(*) FROM blocked_devices WHERE device_id = ?")
                .param(c.platform.deviceId()).query(Long.class).single());
    }

    // A signed entry the merchant never accepted is not a claim, whoever uploads it.
    @Test
    void pendingEntryWithoutAcceptanceIsNotAClaim() throws Exception {
        TestPhones.Customer c = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                m.reader.tap1(NfcLink.clean(c.card), m.terminal.newRequest(400_000).value()));
        assertTrue(c.wallet.approve().isOk()); // signed, never sent
        assertTrue(c.wallet.upload(c.platform).isOk());
        assertEquals(0, c.platform.lastUpload()[0]);
        assertEquals(0, claims.forBatch(c.batchId()).size());
        assertEquals(1L, db.sql("SELECT count(*) FROM log_entries WHERE batch_id = ?").param(c.batchId())
                .query(Long.class).single(), "the entry is still recorded");
    }

    // An acceptance signed by a key we never registered proves nothing.
    @Test
    void acceptanceFromAnUnregisteredKeyIsRefused() throws Exception {
        TestPhones.Customer c = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        TestPhones.pay(m, c, 400_000);
        Platform.Claim real = m.terminal.claims().get(0);
        AcceptanceRecord genuine = AcceptanceRecord.decode(Signed.decode(real.acceptance));
        byte[] body = AcceptanceRecord.body(genuine.entryHash(), genuine.batchId(), genuine.entryNo(),
                genuine.merchantRef(), genuine.posId(), genuine.acceptedAt(), genuine.syncSeq());
        byte[] forged = Signed.of(body, new SoftwareSigner().sign(body)).encoded();
        long[] counts = m.upload(List.of(new Platform.Claim(real.bundle, forged)));
        assertEquals(0, counts[0]);
        assertEquals(1, counts[2], "refused");
        assertEquals(0, claims.forBatch(c.batchId()).size());
    }

    // The certificate must be byte-for-byte the one we issued.
    @Test
    void bundleWithAnotherCertificateIsRefused() throws Exception {
        TestPhones.Customer c = phones().customer(new SoftwareKeys());
        TestPhones.Customer other = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        TestPhones.pay(m, c, 400_000);
        TestPhones.pay(m, other, 100_000); // so the other customer has a log to splice in
        Platform.Claim real = m.terminal.claims().get(0);
        PaymentBundle b = PaymentBundle.decode(real.bundle);
        PaymentBundle otherBundle = PaymentBundle.decode(other.wallet.logBundle());
        byte[] spliced = PaymentBundle.encode(otherBundle.certificate(), b.stamp(), b.entries());
        long[] counts = m.upload(List.of(new Platform.Claim(spliced, real.acceptance)));
        assertEquals(1, counts[2], "refused");
        assertEquals(0, claims.forBatch(c.batchId()).size());
    }

    // A customer can only upload logs of its own batch.
    @Test
    void customerCannotUploadSomeoneElsesBatch() throws Exception {
        TestPhones.Customer victim = phones().customer(new SoftwareKeys());
        TestPhones.Customer other = phones().customer(new SoftwareKeys());
        TestPhones.Merchant m = phones().merchant();
        TestPhones.pay(m, victim, 400_000);
        HttpPlatform.PlatformError e = assertThrows(HttpPlatform.PlatformError.class,
                () -> other.platform.uploadLogCounting(victim.wallet.logBundle(), acceptances(victim)));
        assertEquals("NOT_YOUR_BATCH", e.code);
    }

    private static List<byte[]> acceptances(TestPhones.Customer c) {
        List<byte[]> out = new ArrayList<>();
        for (CustomerWallet.EntryRecord e : c.wallet.entries()) {
            if (e.acceptanceBytes() != null) {
                out.add(e.acceptanceBytes());
            }
        }
        return out;
    }
}
