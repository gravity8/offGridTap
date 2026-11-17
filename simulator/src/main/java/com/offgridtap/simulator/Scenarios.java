package com.offgridtap.simulator;

import static com.offgridtap.simulator.Sim.check;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.PhoneResult;
import com.offgridtap.phone.ReaderSession.Tap1Outcome;
import com.offgridtap.phone.ReaderSession.Tap2Outcome;
import com.offgridtap.phone.ReaderSession.Tap2Result;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.crypto.P256;
import com.offgridtap.protocol.verify.Reason;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * End-to-end scenarios, each one a claim about the system that must hold. `sim scenarios` runs
 * them; so does the simulator's test suite. A failing check throws {@link AssertionError}.
 */
public final class Scenarios {

    public interface Scenario {
        String name();

        String claim();

        void run() throws Exception;
    }

    private static final long BALANCE = 1_500_000;   // ₦15,000
    private static final long OFFLINE = 1_000_000;   // ₦10,000 kept ready offline
    private static final long PRICE = 400_000;       // ₦4,000

    private Scenarios() {
    }

    public static List<Scenario> all() {
        List<Scenario> s = new ArrayList<>();
        s.add(scenario("model_c_round_trip",
                "Hold, offline payment with both phones offline, claim, CLOSE and release match the design's worked example",
                Scenarios::modelCRoundTrip));
        s.add(scenario("customer_delivers_claim",
                "A merchant that never reconnects is still paid when the customer's phone uploads",
                Scenarios::customerDeliversClaim));
        s.add(scenario("nfc_drop_tap1_every_exchange",
                "Tap 1 cut at any exchange, or with any answer lost, can be retried and signs nothing",
                Scenarios::nfcDropTap1));
        s.add(scenario("nfc_drop_tap2_every_exchange",
                "Tap 2 cut at any exchange, or with any answer lost: a retry pays exactly once, one key used",
                Scenarios::nfcDropTap2));
        s.add(scenario("lost_acceptance_resend",
                "If the acceptance never reaches the customer, the re-send gets the stored one and is counted once",
                Scenarios::lostAcceptanceResend));
        s.add(scenario("customer_crash_while_saving_signed_entry",
                "Crash between signing and saving: nothing was sent, the key can't sign again, batch stops (timed release)",
                Scenarios::customerCrashWhileSavingEntry));
        s.add(scenario("customer_crash_while_saving_acceptance",
                "Crash while saving the acceptance: entry stays PENDING, the re-send completes it, paid once",
                Scenarios::customerCrashWhileSavingAcceptance));
        s.add(scenario("merchant_crash_while_saving_acceptance",
                "A merchant that can't save an acceptance doesn't hand it out; after restart the same entry is accepted",
                Scenarios::merchantCrashWhileSavingAcceptance));
        s.add(scenario("concurrent_approve",
                "Two threads approving the same request produce one entry and one signature",
                Scenarios::concurrentApprove));
        s.add(scenario("walk_away_then_pay_elsewhere",
                "A signed but unsent entry is voided by the next payment and still counts against L",
                Scenarios::walkAwayThenPayElsewhere));
        s.add(scenario("stale_stamp_then_refresh",
                "A stamp older than 48 h is declined; after a refresh the same entry is accepted",
                Scenarios::staleStampThenRefresh));
        s.add(scenario("merchant_reboot_needs_sync",
                "After a reboot the merchant has no trusted time and declines until it syncs",
                Scenarios::merchantRebootNeedsSync));
        s.add(scenario("rollback_blocked_by_single_use_keys",
                "Restoring an old app snapshot can't re-spend: the used key refuses, the batch stops",
                Scenarios::rollbackBlocked));
        s.add(scenario("broken_hardware_conflict_detected",
                "If keys could sign twice, a rollback double-spend is caught: both merchants paid once, conflict flagged",
                Scenarios::brokenHardwareConflict));
        return s;
    }

    // ---- scenarios ----

    private static void modelCRoundTrip() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Mama Put");

        check(c.keepOfflineReady(OFFLINE).isOk(), "hold placed and batch issued");
        check(sim.platform.held(c.ref) == OFFLINE && sim.platform.available(c.ref) == 500_000, "₦10,000 held, ₦5,000 available");

        sim.platform.setOnline(false); // both phones offline at the point of sale
        Tap2Result r = Sim.pay(m, c, PRICE);
        check(r.outcome == Tap2Outcome.PAID, "paid offline: " + r);
        check(c.wallet.room() == 600_000, "₦6,000 offline room left");
        sim.platform.setOnline(true);

        check(m.terminal.sync(sim.platform).isOk(), "merchant reconnects and uploads its claim");
        check(sim.platform.merchantPaid(m.ref) == PRICE, "merchant paid ₦4,000");
        check(sim.platform.balance(c.ref) == 1_100_000 && sim.platform.held(c.ref) == 600_000, "₦4,000 captured from the hold");

        check(c.wallet.upload(sim.platform).isOk(), "customer syncs without closing");
        check(sim.platform.merchantPaid(m.ref) == PRICE && sim.platform.duplicateClaims() == 1, "second delivery of the same claim paid once");

        check(c.wallet.close().isOk(), "customer releases offline money: CLOSE signed");
        check(c.wallet.upload(sim.platform).isOk(), "CLOSE uploaded");
        check(sim.platform.held(c.ref) == 0 && sim.platform.available(c.ref) == 1_100_000, "₦6,000 released at once");
        check(c.wallet.status() == CustomerWallet.Status.NONE, "wallet empty, keys deleted");
        check(sim.platform.conflicts().isEmpty(), "no conflicts");
    }

    private static void customerDeliversClaim() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        check(Sim.pay(m, c, PRICE).outcome == Tap2Outcome.PAID, "paid");
        check(c.wallet.upload(sim.platform).isOk(), "customer uploads");
        check(sim.platform.merchantPaid(m.ref) == PRICE, "merchant paid without ever reconnecting");
    }

    private static void nfcDropTap1() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        byte[] req = m.request(PRICE);

        NfcLink probe = NfcLink.clean(c.card);
        check(m.reader.tap1(probe, req) == Tap1Outcome.DELIVERED, "clean tap 1");
        int exchanges = probe.exchanges();
        probe.end();
        for (int k = 0; k < exchanges; k++) {
            check(m.reader.tap1(NfcLink.dropBefore(c.card, k), req) == Tap1Outcome.LINK_LOST, "drop before " + k);
            check(m.reader.tap1(NfcLink.loseAnswerOf(c.card, k), req) == Tap1Outcome.LINK_LOST, "lose answer " + k);
            check(Sim.tap1(m, c, req) == Tap1Outcome.DELIVERED, "retry after fault at " + k);
        }
        check(c.keys.signatureCount() == 0, "tap 1 never signs");
        check(c.wallet.approve().isOk(), "approve");
        check(Sim.tap2(m, c).outcome == Tap2Outcome.PAID, "paid");
    }

    private static void nfcDropTap2() throws Exception {
        int exchanges = countTap2Exchanges();
        for (boolean loseAnswer : new boolean[] {false, true}) {
            for (int k = 0; k < exchanges; k++) {
                Sim sim = new Sim();
                Sim.Customer c = sim.customer(BALANCE);
                Sim.Merchant m = sim.merchant("Kiosk");
                c.keepOfflineReady(OFFLINE);
                check(Sim.tap1(m, c, m.request(PRICE)) == Tap1Outcome.DELIVERED, "tap 1");
                check(c.wallet.approve().isOk(), "approve");

                NfcLink faulty = loseAnswer ? NfcLink.loseAnswerOf(c.card, k) : NfcLink.dropBefore(c.card, k);
                Tap2Result first = m.reader.tap2(faulty);
                String at = (loseAnswer ? "lose answer " : "drop before ") + k + " (first: " + first + ")";
                check(first.outcome != Tap2Outcome.PAID, "fault must show: " + at);
                Tap2Result retry = Sim.tap2(m, c);
                if (loseAnswer && k == exchanges - 1) {
                    // The card received and verified the acceptance; only its answer was lost.
                    // Nothing is left to re-send.
                    check(retry.outcome == Tap2Outcome.NOTHING_WAITING, "nothing to re-send: " + at + ", retry " + retry);
                } else {
                    check(retry.outcome == Tap2Outcome.PAID, "retry pays: " + at + ", retry " + retry);
                }
                check(c.wallet.entries().get(0).status() == CustomerWallet.EntryStatus.ACCEPTED, "customer holds the acceptance: " + at);
                check(m.terminal.acceptedSinceSync() == PRICE, "counted once against the merchant limit: " + at);
                check(c.keys.signatureCount() == 1, "one key used: " + at);
                m.terminal.sync(sim.platform);
                c.wallet.upload(sim.platform);
                check(sim.platform.merchantPaid(m.ref) == PRICE, "merchant paid once: " + at);
            }
        }
    }

    private static int countTap2Exchanges() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(m, c, m.request(PRICE));
        c.wallet.approve();
        NfcLink probe = NfcLink.clean(c.card);
        check(m.reader.tap2(probe).outcome == Tap2Outcome.PAID, "clean tap 2");
        check(probe.exchanges() > 3, "tap 2 needs several chunks");
        return probe.exchanges();
    }

    private static void lostAcceptanceResend() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(m, c, m.request(PRICE));
        c.wallet.approve();
        int last = countTap2Exchanges() - 1;
        // The field drops just before the acceptance reaches the customer phone.
        Tap2Result first = m.reader.tap2(NfcLink.dropBefore(c.card, last));
        check(first.outcome == Tap2Outcome.PAID_UNCONFIRMED, "merchant has the money, customer didn't hear: " + first);
        check(c.wallet.entries().get(0).status() == CustomerWallet.EntryStatus.PENDING, "customer entry still PENDING");
        Tap2Result second = Sim.tap2(m, c);
        check(second.outcome == Tap2Outcome.PAID, "re-send completes: " + second);
        check(Arrays.equals(first.acceptance.encoded(), second.acceptance.encoded()), "same acceptance returned");
        check(m.terminal.acceptedSinceSync() == PRICE, "counted once");
        check(c.wallet.entries().get(0).status() == CustomerWallet.EntryStatus.ACCEPTED, "customer entry ACCEPTED");
    }

    private static void customerCrashWhileSavingEntry() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(m, c, m.request(PRICE));

        Stores.Crashing crashing = new Stores.Crashing(c.store, 1);
        c.reopen(crashing);
        PhoneResult<?> approve = c.wallet.approve();
        check(!approve.isOk() && crashing.crashed(), "crash during the save after signing: " + approve);

        c.reopen(c.store); // app restarts
        check(c.wallet.entries().isEmpty(), "the signed entry was never stored");
        check(Sim.tap2(m, c).outcome == Tap2Outcome.NOTHING_WAITING, "so nothing can be sent");
        PhoneResult<?> again = c.wallet.approve();
        check(again.error() == PhoneResult.Error.BATCH_BROKEN, "key 1 refuses to sign again: " + again);
        check(c.wallet.status() == CustomerWallet.Status.BROKEN, "batch stops; timed release returns the hold");
        check(c.keys.signatureCount() == 1, "exactly one signature ever");
    }

    private static void customerCrashWhileSavingAcceptance() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(m, c, m.request(PRICE));
        c.wallet.approve();

        c.reopen(new Stores.Crashing(c.store, 1));
        Tap2Result first = Sim.tap2(m, c);
        check(first.outcome == Tap2Outcome.PAID_UNCONFIRMED, "customer couldn't save the acceptance: " + first);

        c.reopen(c.store);
        check(c.wallet.entries().get(0).status() == CustomerWallet.EntryStatus.PENDING, "entry PENDING after restart");
        check(Sim.tap2(m, c).outcome == Tap2Outcome.PAID, "re-send completes");
        check(m.terminal.acceptedSinceSync() == PRICE, "counted once");
    }

    private static void merchantCrashWhileSavingAcceptance() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(m, c, m.request(PRICE));
        c.wallet.approve();

        m.reopen(new Stores.Crashing(m.store, 1));
        Tap2Result first = Sim.tap2(m, c);
        check(first.outcome == Tap2Outcome.TERMINAL_ERROR && first.acceptance == null, "no acceptance handed out: " + first);

        m.reopen(m.store);
        Tap2Result second = Sim.tap2(m, c);
        check(second.outcome == Tap2Outcome.PAID, "accepted after restart: " + second);
        check(m.terminal.acceptedSinceSync() == PRICE, "counted once");
    }

    private static void concurrentApprove() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(m, c, m.request(PRICE));
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<PhoneResult<?>> a = new AtomicReference<>();
        AtomicReference<PhoneResult<?>> b = new AtomicReference<>();
        Thread t1 = new Thread(() -> {
            await(go);
            a.set(c.wallet.approve());
        });
        Thread t2 = new Thread(() -> {
            await(go);
            b.set(c.wallet.approve());
        });
        t1.start();
        t2.start();
        go.countDown();
        t1.join();
        t2.join();
        check(a.get().isOk() && b.get().isOk(), "both calls succeed");
        check(c.wallet.entries().size() == 1 && c.keys.signatureCount() == 1, "one entry, one signature");
        check(Sim.tap2(m, c).outcome == Tap2Outcome.PAID, "paid");
    }

    private static void walkAwayThenPayElsewhere() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant a = sim.merchant("Stall A");
        Sim.Merchant b = sim.merchant("Stall B");
        c.keepOfflineReady(OFFLINE);
        Sim.tap1(a, c, a.request(PRICE));
        c.wallet.approve(); // signed, then the customer walks away without tap 2
        check(Sim.pay(b, c, 200_000).outcome == Tap2Outcome.PAID, "pays at stall B");
        List<CustomerWallet.EntryRecord> es = c.wallet.entries();
        check(es.get(0).status() == CustomerWallet.EntryStatus.VOIDED, "entry 1 voided");
        check(Arrays.equals(es.get(1).entry().voidList(), new long[] {1}), "entry 2 names entry 1 in its void list");
        check(c.wallet.room() == OFFLINE - PRICE - 200_000, "the unsent entry still counts against L");
        check(Sim.tap2(a, c).outcome == Tap2Outcome.NOTHING_WAITING, "stall A can no longer collect it offline");
    }

    private static void staleStampThenRefresh() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        c.keepOfflineReady(OFFLINE);
        sim.world.advance(48 * 3600 + 1);
        Sim.Merchant m = sim.merchant("Kiosk"); // synced now
        Tap2Result r = Sim.pay(m, c, PRICE);
        check(r.outcome == Tap2Outcome.DECLINED && r.reason == Reason.STAMP_STALE, "stale stamp declined: " + r);
        check(c.wallet.refreshStamp(sim.platform).isOk(), "customer back online: fresh stamp");
        check(Sim.tap2(m, c).outcome == Tap2Outcome.PAID, "same entry now accepted");
        check(c.keys.signatureCount() == 1, "no second signature");
    }

    private static void merchantRebootNeedsSync() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant m = sim.merchant("Kiosk");
        c.keepOfflineReady(OFFLINE);
        byte[] req = m.request(PRICE);
        m.clock.reboot();
        Sim.tap1(m, c, req);
        c.wallet.approve();
        Tap2Result r = Sim.tap2(m, c);
        check(r.outcome == Tap2Outcome.DECLINED && r.reason == Reason.NO_TRUSTED_TIME, "declined after reboot: " + r);
        check(m.terminal.sync(sim.platform).isOk(), "sync");
        check(Sim.tap2(m, c).outcome == Tap2Outcome.PAID, "accepted after sync");
    }

    private static void rollbackBlocked() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        Sim.Merchant a = sim.merchant("Stall A");
        Sim.Merchant b = sim.merchant("Stall B");
        c.keepOfflineReady(OFFLINE);
        byte[] before = c.store.load(); // the attacker backs up the app's data
        check(Sim.pay(a, c, 900_000).outcome == Tap2Outcome.PAID, "spends ₦9,000 at stall A");
        c.store.save(before); // ... and restores the backup
        c.reopen(c.store);
        check(c.wallet.room() == OFFLINE, "the restored app thinks ₦10,000 is unspent");
        check(Sim.tap1(b, c, b.request(900_000)) == Tap1Outcome.DELIVERED, "tap 1 at stall B");
        PhoneResult<?> r = c.wallet.approve();
        check(r.error() == PhoneResult.Error.BATCH_BROKEN, "key 1 refuses a second entry 1: " + r);
        check(Sim.tap2(b, c).outcome == Tap2Outcome.NOTHING_WAITING, "nothing to pay with");
    }

    private static void brokenHardwareConflict() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(BALANCE);
        BrokenKeys broken = new BrokenKeys();
        c.wallet = CustomerWallet.open(c.store, broken, c.clock);
        c.card = new com.offgridtap.phone.CardService(c.wallet);
        Sim.Merchant a = sim.merchant("Stall A");
        Sim.Merchant b = sim.merchant("Stall B");
        check(c.wallet.refill(sim.platform, c.ref, OFFLINE, Sim.KEYS_PER_BATCH).isOk(), "batch");
        byte[] before = c.store.load();
        check(Sim.pay(a, c, 900_000).outcome == Tap2Outcome.PAID, "stall A accepts entry 1");
        c.store.save(before);
        c.wallet = CustomerWallet.open(c.store, broken, c.clock);
        c.card = new com.offgridtap.phone.CardService(c.wallet);
        check(Sim.pay(b, c, 900_000).outcome == Tap2Outcome.PAID, "stall B accepts a different entry 1 (each log looks valid offline)");
        a.terminal.sync(sim.platform);
        b.terminal.sync(sim.platform);
        check(sim.platform.conflicts().size() == 1, "platform flags the conflict at (batch, 1)");
        check(sim.platform.merchantPaid(a.ref) == 900_000, "first good-faith merchant paid");
        // Paying the second merchant from the loss reserve and blocking the device is Phase 3.
    }

    // ---- helpers ----

    /** Keys that sign as often as asked: what broken Keystore hardware would look like. */
    private static final class BrokenKeys implements SingleUseKeys {
        private final Map<String, List<KeyPair>> batches = new HashMap<>();

        @Override
        public List<ECPublicKey> create(String alias, int n) throws KeyStoreFailure {
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"));
                List<KeyPair> kps = new ArrayList<>();
                List<ECPublicKey> pubs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    KeyPair kp = g.generateKeyPair();
                    kps.add(kp);
                    pubs.add((ECPublicKey) kp.getPublic());
                }
                batches.put(alias, kps);
                return pubs;
            } catch (GeneralSecurityException e) {
                throw new KeyStoreFailure("create", e);
            }
        }

        @Override
        public byte[] sign(String alias, int index, byte[] body) throws KeyStoreFailure {
            try {
                return P256.sign(batches.get(alias).get(index - 1).getPrivate(), body);
            } catch (GeneralSecurityException e) {
                throw new KeyStoreFailure("sign", e);
            }
        }

        @Override
        public void delete(String alias) {
            batches.remove(alias);
        }
    }

    private interface Body {
        void run() throws Exception;
    }

    private static Scenario scenario(String name, String claim, Body body) {
        return new Scenario() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String claim() {
                return claim;
            }

            @Override
            public void run() throws Exception {
                body.run();
            }
        };
    }

    private static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
