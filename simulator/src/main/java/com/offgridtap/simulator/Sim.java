package com.offgridtap.simulator;

import com.offgridtap.phone.BlobStore;
import com.offgridtap.phone.CardService;
import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.PhoneResult;
import com.offgridtap.phone.ReaderSession;
import java.io.IOException;

/** A simulated world: the fake platform, customer phones and merchant phones. */
public final class Sim {

    public static final long START = 1_795_000_000L;
    public static final int KEYS_PER_BATCH = 5;

    public final World world = new World(START);
    public final FakePlatform platform = new FakePlatform(world);

    public Sim() {
    }

    /** A customer phone with its account at the partner. */
    public final class Customer {
        public final byte[] ref = FakePlatform.random(16);
        public final SoftwareKeys keys = new SoftwareKeys();
        public final Stores.Memory store = new Stores.Memory();
        public final World.Phone clock = world.clock();
        /** The platform as this customer's enrolled phone sees it. */
        public final com.offgridtap.phone.Platform platform = Sim.this.platform.forCustomer(ref);
        public CustomerWallet wallet;
        public CardService card;

        Customer(long balance) throws IOException {
            Sim.this.platform.openAccount(ref, balance);
            reopen(store);
        }

        /** "Restarts the app" on this store; keys and clock survive like hardware. */
        public void reopen(BlobStore s) throws IOException {
            wallet = CustomerWallet.open(s, keys, clock, Sim.this.platform.root());
            card = new CardService(wallet);
        }

        public PhoneResult<?> keepOfflineReady(long amount) {
            return wallet.refill(platform, amount, KEYS_PER_BATCH);
        }
    }

    /** A merchant POS, onboarded and synced. */
    public final class Merchant {
        public final byte[] ref = FakePlatform.random(16);
        public final byte[] posId = FakePlatform.random(16);
        public final SoftwareSigner posKey = new SoftwareSigner();
        public final Stores.Memory store = new Stores.Memory();
        public final World.Phone clock = world.clock();
        public MerchantTerminal terminal;
        public ReaderSession reader;

        Merchant(String name) throws IOException {
            reopen(store);
            terminal.provision(platform.provisionMerchant(ref, posId, posKey.publicKey(), name));
            check(terminal.sync(platform).isOk(), "merchant sync");
        }

        public void reopen(BlobStore s) throws IOException {
            terminal = MerchantTerminal.open(s, posKey, clock, Sim.this.platform.root());
            reader = new ReaderSession(terminal);
        }

        public byte[] request(long amount) {
            return terminal.newRequest(amount).value();
        }
    }

    public Customer customer(long balance) throws IOException {
        return new Customer(balance);
    }

    public Merchant merchant(String name) throws IOException {
        return new Merchant(name);
    }

    /** Tap 1 over a clean link. */
    public static ReaderSession.Tap1Outcome tap1(Merchant m, Customer c, byte[] request) {
        NfcLink link = NfcLink.clean(c.card);
        ReaderSession.Tap1Outcome o = m.reader.tap1(link, request);
        link.end();
        return o;
    }

    /** Tap 2 over a clean link. */
    public static ReaderSession.Tap2Result tap2(Merchant m, Customer c) {
        NfcLink link = NfcLink.clean(c.card);
        ReaderSession.Tap2Result r = m.reader.tap2(link);
        link.end();
        return r;
    }

    /** A whole offline payment: request, tap 1, customer approves, tap 2. */
    public static ReaderSession.Tap2Result pay(Merchant m, Customer c, long amount) {
        ReaderSession.Tap1Outcome t1 = tap1(m, c, m.request(amount));
        if (t1 != ReaderSession.Tap1Outcome.DELIVERED) {
            throw new AssertionError("tap 1: " + t1);
        }
        PhoneResult<?> approved = c.wallet.approve();
        if (!approved.isOk()) {
            throw new AssertionError("approve: " + approved);
        }
        return tap2(m, c);
    }

    static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError(what);
        }
    }
}
