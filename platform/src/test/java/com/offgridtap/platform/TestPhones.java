package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CardService;
import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.MerchantTerminal;
import com.offgridtap.phone.Platform;
import com.offgridtap.phone.ReaderSession;
import com.offgridtap.phone.SingleUseKeys;
import com.offgridtap.protocol.crypto.RootKey;
import com.offgridtap.simulator.HttpPlatform;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.NfcLink;
import com.offgridtap.simulator.SoftwareSigner;
import com.offgridtap.simulator.Stores;
import com.offgridtap.simulator.World;
import java.util.List;
import java.util.UUID;

/** Simulated customer and merchant phones talking to the running platform and mock bank. */
final class TestPhones {

    final String platformUrl;
    final String bankUrl;
    final World world;
    /** The root key the phones ship with (fetched from the sandbox once, as a dev tool does). */
    final RootKey root;

    TestPhones(String platformUrl, String bankUrl, World world) throws java.io.IOException {
        this.platformUrl = platformUrl;
        this.bankUrl = bankUrl;
        this.world = world;
        this.root = new HttpPlatform(platformUrl).sandboxRootKey();
    }

    Customer customer(SingleUseKeys keys) throws Exception {
        return new Customer(keys, 1_500_000, 1_000_000);
    }

    Merchant merchant() throws Exception {
        return new Merchant(null);
    }

    /** A merchant whose registered settlement account is {@code account}. */
    Merchant merchant(String account) throws Exception {
        return new Merchant(account);
    }

    /** A customer phone enrolled with the platform, holding a Model C batch. */
    final class Customer {
        final String bankId = "cust-" + UUID.randomUUID();
        final MockBankClient bank = new MockBankClient(bankUrl);
        final HttpPlatform platform = new HttpPlatform(platformUrl);
        final Stores.Memory store = new Stores.Memory();
        final SingleUseKeys keys;
        final World.Phone clock = world.clock();
        CustomerWallet wallet;
        CardService card;

        Customer(SingleUseKeys keys, long balance, long offline) throws Exception {
            this.keys = keys;
            bank.openAccount(bankId, balance);
            platform.enrol(bank.token(bankId));
            reopen();
            assertTrue(wallet.refill(platform, offline, 5).isOk(), "refill");
        }

        void reopen() throws Exception {
            wallet = CustomerWallet.open(store, keys, clock, root);
            card = new CardService(wallet);
        }

        byte[] batchId() {
            return wallet.certificate().batchId();
        }

        String holdRef() {
            return new String(wallet.certificate().holdRef(), java.nio.charset.StandardCharsets.US_ASCII);
        }
    }

    /** A merchant POS registered with the platform. */
    final class Merchant {
        final byte[] ref = PlatformTestSupport.randomId();
        final byte[] posId = PlatformTestSupport.randomId();
        final SoftwareSigner pos = new SoftwareSigner();
        final HttpPlatform platform = new HttpPlatform(platformUrl);
        final Stores.Memory store = new Stores.Memory();
        final World.Phone clock = world.clock();
        final MerchantTerminal terminal;
        final ReaderSession reader;
        final String account;

        Merchant(String account) throws Exception {
            this.account = account == null ? "sandbox-" + java.util.HexFormat.of().formatHex(ref) : account;
            terminal = MerchantTerminal.open(store, pos, clock, root);
            terminal.provision(platform.provisionMerchant(ref, posId, pos.publicKey(), "Stall", this.account));
            assertTrue(terminal.sync(platform).isOk(), "merchant sync");
            reader = new ReaderSession(terminal);
        }

        long[] upload(List<Platform.Claim> list) throws Exception {
            platform.uploadClaims(list);
            return platform.lastUpload();
        }

        /** Uploads every claim the terminal holds. */
        long[] uploadAll() throws Exception {
            return upload(terminal.claims());
        }
    }

    static void pay(Merchant m, Customer c, long amount) {
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED,
                m.reader.tap1(NfcLink.clean(c.card), m.terminal.newRequest(amount).value()));
        assertTrue(c.wallet.approve().isOk());
        ReaderSession.Tap2Result r = m.reader.tap2(NfcLink.clean(c.card));
        assertEquals(ReaderSession.Tap2Outcome.PAID, r.outcome, r.toString());
    }
}
