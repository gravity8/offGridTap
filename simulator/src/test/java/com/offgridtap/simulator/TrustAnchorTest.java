package com.offgridtap.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.Platform;
import com.offgridtap.phone.PhoneResult;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.verify.Reason;
import java.io.IOException;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The phones trust OffGridTap keys only through the root key they ship with, and accept a
 * merchant sync only if it is genuine, fresh and newer than the last. A rejected sync changes
 * nothing; the terminal keeps its old state and goes stale 12 h after its last good sync.
 */
class TrustAnchorTest {

    private static final long HOUR = 3600;

    /** Forwards to the fake platform, letting a test rewrite the sync answer in transit. */
    private static Platform intercept(FakePlatform p, UnaryOperator<byte[]> syncAnswer) {
        return new Platform() {
            @Override
            public byte[] challenge() throws IOException {
                return p.challenge();
            }

            @Override
            public BatchGrant requestBatch(byte[] challenge, long amount, List<SingleUseKeys.CreatedKey> keys)
                    throws IOException {
                return p.requestBatch(challenge, amount, keys);
            }

            @Override
            public byte[] refreshStamp(byte[] batchId) throws IOException {
                return p.refreshStamp(batchId);
            }

            @Override
            public void uploadLog(byte[] bundle, List<byte[]> acceptances) throws IOException {
                p.uploadLog(bundle, acceptances);
            }

            @Override
            public byte[] merchantSync(byte[] signedRequest) throws IOException {
                return syncAnswer.apply(p.merchantSync(signedRequest));
            }

            @Override
            public void uploadClaims(List<Claim> claims) throws IOException {
                p.uploadClaims(claims);
            }
        };
    }

    private static long syncedSeq(PhoneResult<com.offgridtap.protocol.message.MerchantSync> r) {
        return r.value().syncSeq();
    }

    @Test
    void alteredSyncAnswerIsRejectedAndChangesNothing() throws Exception {
        Sim sim = new Sim();
        Sim.Merchant m = sim.merchant("Kiosk");
        PhoneResult<?> r = m.terminal.sync(intercept(sim.platform, b -> {
            byte[] t = b.clone();
            t[t.length / 2] ^= 0x01; // one bit flipped in transit
            return t;
        }));
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, r.error());
        Sim.Customer c = sim.customer(1_500_000);
        assertTrue(c.keepOfflineReady(1_000_000).isOk());
        assertEquals(ReaderSession.Tap2Outcome.PAID, Sim.pay(m, c, 100_000).outcome, "old sync still in force");
    }

    @Test
    void replayedSyncAnswerIsRejected() throws Exception {
        Sim sim = new Sim();
        Sim.Merchant m = sim.merchant("Kiosk");
        byte[][] captured = new byte[1][];
        assertTrue(m.terminal.sync(intercept(sim.platform, b -> {
            captured[0] = b;
            return b;
        })).isOk());
        PhoneResult<?> replay = m.terminal.sync(intercept(sim.platform, b -> captured[0]));
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, replay.error(), "old answer: wrong nonce");
    }

    @Test
    void lowerSyncSequenceIsRejected() throws Exception {
        Sim sim = new Sim();
        Sim.Merchant m = sim.merchant("Kiosk"); // sync 1
        long before = syncedSeq(m.terminal.sync(sim.platform)); // sync 2
        sim.platform.rewindSyncSequences();
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, m.terminal.sync(sim.platform).error(),
                "a genuine answer with sequence 1 after " + before);
    }

    @Test
    void keyListRollbackIsRejected() throws Exception {
        Sim sim = new Sim();
        sim.platform.publishKeyList(5);
        Sim.Merchant m = sim.merchant("Kiosk");
        sim.platform.publishKeyList(4);
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, m.terminal.sync(sim.platform).error());

        Sim.Customer c = sim.customer(1_500_000);
        sim.platform.publishKeyList(6);
        assertTrue(c.keepOfflineReady(1_000_000).isOk());
        assertTrue(c.wallet.close().isOk());
        assertTrue(c.wallet.upload(c.platform).isOk());
        sim.platform.publishKeyList(5);
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, c.keepOfflineReady(1_000_000).error(),
                "the customer phone keeps the highest version across batches");
    }

    @Test
    void phonesWithAnotherRootTrustNothingFromThisPlatform() throws Exception {
        Sim sim = new Sim();
        FakePlatform other = new FakePlatform(sim.world);
        Sim.Merchant m = sim.merchant("Kiosk");
        MerchantTerminal stranger = MerchantTerminal.open(new Stores.Memory(), m.posKey, m.clock, other.root());
        assertTrue(stranger.provision(m.terminal.credential().envelope().encoded()).isOk());
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, stranger.sync(sim.platform).error());

        Sim.Customer c = sim.customer(1_500_000);
        CustomerWallet w = CustomerWallet.open(new Stores.Memory(), new SoftwareKeys(), c.clock, other.root());
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH, w.refill(c.platform, 1_000_000, Sim.KEYS_PER_BATCH).error());
    }

    // Revoking a key is a new signed list, not an app release: after its next sync the merchant
    // declines a batch whose stamp the revoked key signed.
    @Test
    void revokedStampKeyIsDeclinedAfterTheNextSync() throws Exception {
        Sim sim = new Sim();
        Sim.Merchant m = sim.merchant("Kiosk");
        Sim.Customer c = sim.customer(1_500_000);
        assertTrue(c.keepOfflineReady(1_000_000).isOk());
        sim.platform.publishKeyList(2, com.offgridtap.protocol.crypto.TrustedKeys.Purpose.STAMP);
        assertTrue(m.terminal.sync(sim.platform).isOk());
        ReaderSession.Tap2Result r = Sim.pay(m, c, 100_000);
        assertEquals(ReaderSession.Tap2Outcome.DECLINED, r.outcome);
        assertEquals(Reason.STAMP_SIGNATURE, r.reason);
    }

    @Test
    void terminalGoesStaleTwelveHoursAfterItsLastGoodSync() throws Exception {
        Sim sim = new Sim();
        Sim.Merchant m = sim.merchant("Kiosk");
        Sim.Customer c = sim.customer(1_500_000);
        assertTrue(c.keepOfflineReady(1_000_000).isOk());
        sim.world.advance(11 * HOUR);
        assertEquals(PhoneResult.Error.PLATFORM_MISMATCH,
                m.terminal.sync(intercept(sim.platform, b -> new byte[] {0})).error());
        sim.world.advance(2 * HOUR);
        assertTrue(c.wallet.refreshStamp(c.platform).isOk());
        ReaderSession.Tap1Outcome t1 = Sim.tap1(m, c, m.request(100_000));
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED, t1);
        assertTrue(c.wallet.approve().isOk());
        ReaderSession.Tap2Result t2 = Sim.tap2(m, c);
        assertEquals(ReaderSession.Tap2Outcome.DECLINED, t2.outcome);
        assertEquals(Reason.MERCHANT_NOT_SYNCED, t2.reason);
    }
}
