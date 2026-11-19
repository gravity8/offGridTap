package com.offgridtap.simulator;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.protocol.message.MerchantCredential;
import com.offgridtap.protocol.message.PaymentBundle;
import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;
import java.nio.charset.StandardCharsets;

/**
 * {@code sim demo} narrates one Model C payment end to end against the in-memory fake platform;
 * {@code sim demo --live} runs the same story against the real platform and mock bank over HTTP.
 * {@code sim scenarios} runs every scenario and exits non-zero if any fails.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        String cmd = args.length == 0 ? "demo" : args[0];
        switch (cmd) {
            case "demo":
                if (java.util.Arrays.asList(args).contains("--live")) {
                    new LiveDemo(option(args, "--platform", "http://localhost:8080"),
                            option(args, "--bank", "http://localhost:8081"), System.out).run();
                } else {
                    demo();
                }
                break;
            case "scenarios":
                System.exit(scenarios() ? 0 : 1);
                break;
            default:
                System.err.println("usage: sim [demo [--live [--platform URL] [--bank URL]] | scenarios]");
                System.exit(2);
        }
    }

    private static void demo() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(1_500_000);
        Sim.Merchant m = sim.merchant("Mama Put");

        say("Customer has " + naira(sim.platform.balance(c.ref)) + " at their bank.");
        c.keepOfflineReady(1_000_000);
        say("\"Keep offline money ready\": " + naira(1_000_000) + ". The bank places a hold; OffGridTap certifies a "
                + Sim.KEYS_PER_BATCH + "-key batch.");
        balances(sim, c);

        sim.platform.setOnline(false);
        say("\nNetwork goes down. Both phones are offline.");
        byte[] request = m.request(400_000);
        say("Merchant enters " + naira(400_000) + ". Customer taps (tap 1).");
        ReaderSession.Tap1Outcome t1 = Sim.tap1(m, c, request);
        Signed[] parts = PaymentBundle.decodeRequest(request);
        say("  tap 1: " + t1 + ". Customer's screen: pay " + naira(PaymentRequest.decode(parts[1]).amount()) + " to "
                + new String(MerchantCredential.decode(parts[0]).displayName(), StandardCharsets.UTF_8)
                + " (verified merchant)");
        c.wallet.approve();
        say("  Customer approves with device PIN; entry 1 signed with single-use key 1 and saved as PENDING.");
        ReaderSession.Tap2Result t2 = Sim.tap2(m, c);
        say("  tap 2: " + t2 + ". Merchant ran all 12 checks offline and returned a signed acceptance.");
        say("  Offline room left on the phone: " + naira(c.wallet.room()));

        sim.platform.setOnline(true);
        say("\nNetwork is back.");
        m.terminal.sync(sim.platform);
        say("Merchant phone syncs: claim uploaded, partner captures " + naira(400_000) + " from the hold and pays "
                + "the merchant (" + naira(sim.platform.merchantPaid(m.ref)) + " received).");
        c.wallet.upload(sim.platform);
        say("Customer phone syncs too: same claim, paid once (duplicates seen: " + sim.platform.duplicateClaims() + ").");
        balances(sim, c);

        say("\nCustomer wants to send money online: \"Release my offline money\".");
        c.wallet.close();
        c.wallet.upload(sim.platform);
        say("CLOSE signed with the next key and uploaded; the partner releases the unused "
                + naira(600_000) + " at once.");
        balances(sim, c);
        say("Wallet: " + c.wallet.status() + ". Keys deleted. Signatures made: " + c.keys.signatureCount() + ".");
    }

    private static String option(String[] args, String name, String fallback) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (args[i].equals(name)) {
                return args[i + 1];
            }
        }
        return fallback;
    }

    private static boolean scenarios() {
        int failed = 0;
        for (Scenarios.Scenario s : Scenarios.all()) {
            try {
                s.run();
                System.out.println("PASS  " + s.name() + "\n      " + s.claim());
            } catch (Throwable t) {
                failed++;
                System.out.println("FAIL  " + s.name() + "\n      " + s.claim() + "\n      -> " + t.getMessage());
            }
        }
        System.out.println();
        System.out.println(failed == 0 ? "All " + Scenarios.all().size() + " scenarios passed."
                : failed + " scenario(s) failed.");
        return failed == 0;
    }

    private static void balances(Sim sim, Sim.Customer c) {
        say(String.format("  bank: balance %s · held %s · available %s · offline room %s",
                naira(sim.platform.balance(c.ref)), naira(sim.platform.held(c.ref)),
                naira(sim.platform.available(c.ref)),
                naira(c.wallet.status() == CustomerWallet.Status.ACTIVE ? c.wallet.room() : 0)));
    }

    private static String naira(long kobo) {
        return String.format("₦%,d", kobo / 100);
    }

    private static void say(String s) {
        System.out.println(s);
    }
}
