package com.offgridtap.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.phone.CustomerWallet;
import com.offgridtap.phone.ReaderSession;
import java.io.File;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The wallet survives an app restart from disk in the middle of a payment. */
class FileStoreTest {

    @TempDir
    Path dir;

    @Test
    void walletContinuesAPaymentAfterRestartFromDisk() throws Exception {
        Sim sim = new Sim();
        Sim.Customer c = sim.customer(1_500_000);
        Stores.FileBacked file = new Stores.FileBacked(new File(dir.toFile(), "wallet.snapshot"));
        c.reopen(file);
        Sim.Merchant m = sim.merchant("Kiosk");
        assertTrue(c.keepOfflineReady(1_000_000).isOk());
        assertEquals(ReaderSession.Tap1Outcome.DELIVERED, Sim.tap1(m, c, m.request(400_000)));
        assertTrue(c.wallet.approve().isOk());

        c.reopen(new Stores.FileBacked(new File(dir.toFile(), "wallet.snapshot"))); // process restarted

        assertEquals(CustomerWallet.EntryStatus.PENDING, c.wallet.entries().get(0).status());
        assertEquals(ReaderSession.Tap2Outcome.PAID, Sim.tap2(m, c).outcome);
        assertEquals(600_000, c.wallet.room());
        assertTrue(!new File(dir.toFile(), "wallet.snapshot.tmp").exists(), "no temp file left behind");
    }
}
