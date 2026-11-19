package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.platform.settlement.Alerts;
import com.offgridtap.platform.settlement.Reconciliation;
import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.simulator.MockBankClient;
import com.offgridtap.simulator.SoftwareKeys;
import com.offgridtap.simulator.World;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Reconciliation compares the bank with the ledger. It repairs only what is safe to repeat
 * (releasing a hold nobody uses, retrying an idempotent release) and reports everything else:
 * the ledger holds what the bank confirmed, so a difference is something we never instructed.
 */
class ReconciliationIntegrationTest extends PlatformTestSupport {

    private static final long HOUR = 3600;
    private static final HexFormat HEX = HexFormat.of();

    @Autowired
    Reconciliation reconciliation;

    @Autowired
    SettlementWorker worker;

    @Autowired
    Alerts alerts;

    private final World world = new World(Instant.now().getEpochSecond());
    private MockBankClient bank;

    private TestPhones phones() throws java.io.IOException {
        bank = new MockBankClient(bankUrl);
        return new TestPhones(platformUrl(), bankUrl, world);
    }

    @AfterEach
    void bankBackToNormalAndInvariantsHold() throws Exception {
        new MockBankClient(bankUrl).outage("release", false);
        assertEquals(List.of(), invariants.violations());
    }

    // The Phase 2 gap: issuing placed a hold, failed, and the release that should follow was
    // lost. The customer's money would stay frozen. Reconciliation finds the hold (no batch uses
    // it) once it is older than the grace period, and releases it.
    @Test
    void holdWithNoBatchIsReleasedAfterTheGracePeriod() throws Exception {
        bank = new MockBankClient(bankUrl);
        String customer = "cust-" + UUID.randomUUID();
        bank.openAccount(customer, 500_000);
        String ref = bank.placeHold(customer, 300_000, Instant.now().getEpochSecond() + 30 * 24 * HOUR,
                "orphan-test-" + UUID.randomUUID());
        assertEquals(300_000, bank.held(customer));

        reconciliation.reconcile(Instant.now());
        assertEquals(300_000, bank.held(customer), "too new: issuing may still be running");

        reconciliation.reconcile(Instant.now().plusSeconds(2 * HOUR));
        assertEquals(0, bank.held(customer), "orphan released");
        assertEquals(500_000, bank.balance(customer));
        assertTrue(alerts.raised("ORPHAN_HOLD_RELEASED", ref));
    }

    // A healthy batch matches. If the bank then releases part of the hold on its own (a freeze,
    // a court order, an error), the ledger is not "corrected": a person is told.
    @Test
    void holdChangedAtTheBankWithoutUsIsReported() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 300_000);
        m.uploadAll();
        worker.drain(Instant.now());
        String batch = HEX.formatHex(c.batchId());

        reconciliation.reconcile(Instant.now());
        assertFalse(alerts.raised("RECON_MISMATCH", batch), "captured 300,000 on both sides");

        bank.releaseHold(c.holdRef(), 100_000);
        reconciliation.reconcile(Instant.now());
        assertTrue(alerts.raised("RECON_MISMATCH", batch));
    }

    // A CLOSE release died because the bank was down past every retry. Reconciliation queues it
    // again (the bank deduplicates by our release ID), and the money comes back.
    @Test
    void releaseThatDiedOfAnOutageIsRetried() throws Exception {
        TestPhones p = phones();
        TestPhones.Customer c = p.customer(new SoftwareKeys());
        TestPhones.Merchant m = p.merchant();
        TestPhones.pay(m, c, 400_000);
        m.uploadAll();
        Instant t = Instant.now();
        worker.drain(t);
        byte[] batch = c.batchId(); // the wallet forgets the batch once its CLOSE is uploaded

        bank.outage("release", true);
        assertTrue(c.wallet.close().isOk());
        assertTrue(c.wallet.upload(c.platform).isOk());
        t = Instant.now().plusSeconds(1); // the release is due from the CLOSE upload on
        worker.drain(t);
        worker.drain(t.plusSeconds(10));
        worker.drain(t.plusSeconds(60));
        String key = HEX.formatHex(batch) + ":CLOSE";
        assertTrue(alerts.raised("RELEASE_DEAD", key));
        assertEquals(600_000, bank.held(c.bankId), "L − T still held");

        bank.outage("release", false);
        assertTrue(reconciliation.reconcile(t.plusSeconds(120)).releasesRequeued() >= 1);
        worker.drain(t.plusSeconds(120));
        assertEquals(0, bank.held(c.bankId));
        assertEquals("DONE", db.sql("SELECT state FROM hold_releases WHERE batch_id = ? AND reason = 'CLOSE'")
                .param(batch).query(String.class).single());
        reconciliation.reconcile(t.plusSeconds(180));
        assertFalse(alerts.raised("RECON_MISMATCH", HEX.formatHex(batch)));
    }
}
