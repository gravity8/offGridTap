package com.offgridtap.simulator;

import com.offgridtap.phone.CardService;
import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.ReaderSession;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Instant;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * {@code sim demo --live}: the full Model C story against the real platform and the mock bank,
 * over HTTP. Hold → offline payment → claim → capture → payout → CLOSE → release. The phones are
 * simulated (software keys, simulated NFC); everything else is the real backend, so settlement
 * happens in the platform's worker and the demo waits for the bank to show it.
 */
public final class LiveDemo {

    private static final long BALANCE = 1_500_000;
    private static final long OFFLINE = 1_000_000;
    private static final long PRICE = 400_000;
    private static final long WAIT_MILLIS = 30_000;

    private final String platformUrl;
    private final String bankUrl;
    private final PrintStream out;

    public LiveDemo(String platformUrl, String bankUrl, PrintStream out) {
        this.platformUrl = platformUrl;
        this.bankUrl = bankUrl;
        this.out = out;
    }

    /** Runs the story; throws if any step doesn't happen. */
    public void run() throws Exception {
        World world = new World(Instant.now().getEpochSecond());
        MockBankClient bank = new MockBankClient(bankUrl);

        // Customer: an account at the partner, an enrolled phone.
        String customer = "demo-" + UUID.randomUUID();
        bank.openAccount(customer, BALANCE);
        HttpPlatform customerPlatform = new HttpPlatform(platformUrl);
        // A real app ships the root key in its build; this dev tool asks the sandbox for it.
        com.offgridtap.protocol.crypto.RootKey root = customerPlatform.sandboxRootKey();
        customerPlatform.enrol(bank.token(customer));
        SoftwareKeys keys = new SoftwareKeys();
        CustomerWallet wallet = CustomerWallet.open(new Stores.Memory(), keys, world.clock(), root);
        CardService card = new CardService(wallet);
        say("Customer has " + naira(bank.balance(customer)) + " at their bank; phone enrolled with OffGridTap.");

        check(wallet.refill(customerPlatform, OFFLINE, Sim.KEYS_PER_BATCH).isOk(), "keep offline money ready");
        String holdRef = new String(wallet.certificate().holdRef(), java.nio.charset.StandardCharsets.US_ASCII);
        say("\"Keep offline money ready\": the bank holds " + naira(bank.held(customer)) + " (" + holdRef
                + "); OffGridTap certified a " + Sim.KEYS_PER_BATCH + "-key batch only after the hold was confirmed.");
        balances(bank, customer, wallet);

        // Merchant: onboarded (sandbox), synced.
        byte[] merchantRef = FakePlatform.random(16);
        String account = "demo-" + UUID.randomUUID();
        HttpPlatform merchantPlatform = new HttpPlatform(platformUrl);
        SoftwareSigner pos = new SoftwareSigner();
        MerchantTerminal terminal = MerchantTerminal.open(new Stores.Memory(), pos, world.clock(), root);
        check(terminal.provision(merchantPlatform.provisionMerchant(merchantRef, FakePlatform.random(16),
                pos.publicKey(), "Mama Put", account)).isOk(), "merchant provisioned");
        check(terminal.sync(merchantPlatform).isOk(), "merchant sync");
        ReaderSession reader = new ReaderSession(terminal);
        say("Merchant \"Mama Put\" onboarded; payouts go to its registered account only.");

        say("\nNetwork goes down. Only NFC between the two phones from here.");
        check(reader.tap1(NfcLink.clean(card), terminal.newRequest(PRICE).value())
                == ReaderSession.Tap1Outcome.DELIVERED, "tap 1");
        say("  tap 1: request for " + naira(PRICE) + " delivered; customer sees the verified merchant name.");
        check(wallet.approve().isOk(), "approve");
        say("  Customer approves; entry 1 signed by single-use key 1, saved PENDING before anything is sent.");
        ReaderSession.Tap2Result t2 = reader.tap2(NfcLink.clean(card));
        check(t2.outcome == ReaderSession.Tap2Outcome.PAID, "tap 2: " + t2);
        say("  tap 2: merchant ran the 12 checks offline and signed an acceptance. Offline room left: "
                + naira(wallet.room()));

        say("\nNetwork is back.");
        check(terminal.uploadClaims(merchantPlatform).isOk(), "merchant upload");
        say("Merchant uploads its claim. The platform re-verifies the whole log and the acceptance,"
                + " then queues the capture.");
        await("merchant paid", () -> paidTo(bank, account), PRICE);
        say("Partner captured " + naira(PRICE) + " from the hold and paid the merchant: "
                + naira(bank.paidTo(account)) + " received.");
        check(wallet.upload(customerPlatform).isOk(), "customer upload");
        long[] counts = customerPlatform.lastUpload();
        say("Customer phone uploads too: the same claim is a duplicate (" + counts[1] + "), paid once.");
        balances(bank, customer, wallet);

        say("\nCustomer wants to pay online: \"Release my offline money\".");
        check(wallet.close().isOk(), "CLOSE");
        check(wallet.upload(customerPlatform).isOk(), "CLOSE upload");
        await("hold released", () -> held(bank, customer), 0);
        say("CLOSE signed with the reserved key; the platform found T = " + naira(PRICE)
                + " and the partner released the unused " + naira(OFFLINE - PRICE) + ".");
        balances(bank, customer, wallet);
        check(bank.balance(customer) == BALANCE - PRICE, "customer charged exactly once");
        check(bank.captured(holdRef) == PRICE, "captured exactly once");
        say("Done: customer charged " + naira(PRICE) + " once, merchant paid once, nothing left held. Signatures"
                + " made by the phone: " + keys.signatureCount() + ".");
    }

    private void await(String what, LongSupplier value, long expected) throws InterruptedException {
        long until = System.currentTimeMillis() + WAIT_MILLIS;
        while (value.getAsLong() != expected) {
            if (System.currentTimeMillis() > until) {
                throw new IllegalStateException("timed out waiting for: " + what
                        + " (is the platform's settlement worker running?)");
            }
            Thread.sleep(200);
        }
    }

    private static long paidTo(MockBankClient bank, String account) {
        try {
            return bank.paidTo(account);
        } catch (IOException e) {
            return -1;
        }
    }

    private static long held(MockBankClient bank, String customer) {
        try {
            return bank.held(customer);
        } catch (IOException e) {
            return -1;
        }
    }

    private void balances(MockBankClient bank, String customer, CustomerWallet wallet) throws IOException {
        long balance = bank.balance(customer);
        long held = bank.held(customer);
        say(String.format("  bank: balance %s · held %s · available %s · offline room %s", naira(balance),
                naira(held), naira(balance - held),
                naira(wallet.status() == CustomerWallet.Status.ACTIVE ? wallet.room() : 0)));
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new IllegalStateException("demo step failed: " + what);
        }
    }

    private static String naira(long kobo) {
        return String.format("₦%,d", kobo / 100);
    }

    private void say(String s) {
        out.println(s);
    }
}
